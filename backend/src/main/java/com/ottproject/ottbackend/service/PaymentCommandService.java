package com.ottproject.ottbackend.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.dto.MembershipSubscribeRequestDto;
import com.ottproject.ottbackend.dto.PaymentCheckoutCreateRequestDto;
import com.ottproject.ottbackend.dto.PaymentCheckoutCreateSuccessResponseDto;
import com.ottproject.ottbackend.dto.PaymentSucceededEventDto;
import com.ottproject.ottbackend.dto.PaymentWebhookEventDto;
import com.ottproject.ottbackend.entity.IdempotencyKey;
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.OutboxEvent;
import com.ottproject.ottbackend.entity.Payment;
import com.ottproject.ottbackend.entity.PaymentMethod;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.IdempotencyKeyStatus;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
import com.ottproject.ottbackend.enums.PaymentMethodType;
import com.ottproject.ottbackend.enums.PaymentProvider;
import com.ottproject.ottbackend.enums.PaymentStatus;
import com.ottproject.ottbackend.exception.DuplicateIdempotentRequestException;
import com.ottproject.ottbackend.exception.DuplicateWebhookEventException;
import com.ottproject.ottbackend.mybatis.PaymentQueryMapper;
import com.ottproject.ottbackend.repository.IdempotencyKeyRepository;
import com.ottproject.ottbackend.repository.MembershipPlanRepository;
import com.ottproject.ottbackend.repository.MembershipSubscriptionRepository;
import com.ottproject.ottbackend.repository.OutboxEventRepository;
import com.ottproject.ottbackend.repository.PaidPlaybackRepository;
import com.ottproject.ottbackend.repository.PaymentMethodRepository;
import com.ottproject.ottbackend.repository.PaymentRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * PaymentCommandService
 *
 * 큰 흐름
 * - 결제 쓰기 흐름(체크아웃 생성, 웹훅 반영, 환불)을 처리한다.
 * - 게이트웨이 어댑터와 멱등키, 재검증 로직을 통해 안정성을 보장한다.
 *
 * 메서드 개요
 * - verifyWebhook: 웹훅 기본 검증
 * - parseWebhookPayload: 웹훅 페이로드 파싱
 * - checkout: 체크아웃 세션 생성(멱등키 선삽입으로 중복 차단)
 * - applyWebhookEvent: SUCCEEDED/FAILED/CANCELED/REFUNDED 상태 전이 및 구독 반영
 * - refundIfEligible: 7일 이내·결제 후 4화 이상 미재생 정책 검증 후 환불 실행
 *
 * 결제 확정의 이중 지급 방어 구조
 * - 확정 경로는 셋이다: 클라 확정(completePayment) / 웹훅(applyWebhookEvent) / 대사 배치(reconcilePending).
 *   셋 다 markSucceededAndProvision 으로 수렴하고, 그 멱등 가드는 "이미 SUCCEEDED 면 return" 이다.
 * - 이 가드가 유효하려면 상태를 "잠그고" 읽어야 한다. 락 없이 읽으면 클라 확정과 웹훅이
 *   (설계상 동시에 일어나는 정상 흐름이다) 둘 다 가드를 통과해 멤버십을 두 번 지급한다.
 * - 그래서 세 경로 모두 "PG 재검증(트랜잭션 밖) → 락+상태 재확인+지급(짧은 트랜잭션)" 으로 쪼갠다.
 *   락 구간에 외부 API 호출을 넣지 않기 위한 분리다(9절). RecurringBillingService.retryBilling 과 같은 형태.
 */
@Slf4j // 로깅
@Service // 스프링 빈 등록
@RequiredArgsConstructor // 생성자 주입
@Transactional // 쓰기 트랜잭션
public class PaymentCommandService { // 결제 쓰기 서비스
    private final MembershipPlanRepository membershipPlanRepository; // 플랜 리포지토리
    private final PaymentRepository paymentRepository; // 결제 리포지토리
    private final UserRepository userRepository; // 락 대기 상한 설정, 결제 확정 직렬화용 사용자 행 락
    private final IdempotencyKeyRepository idempotencyKeyRepository; // 멱등키 리포지토리

    private final PaymentGateway paymentGateway; // 게이트웨이 어댑터(IMPORT 구현 주입)
    private final PlayerProgressReadService playerProgressReadService; // 플레이어 진행률 읽기 서비스(누적 시청 검증)
    private final PaidPlaybackRepository paidPlaybackRepository; // 유료 회차 재생 시각(환불 판정)
    private final MembershipSubscriptionRepository subscriptionRepository; // 구독 리포지토리(웹훅 전이 반영)
    private final PaymentQueryMapper paymentQueryMapper; // 결제 조회 매퍼
    private final PaymentMethodRepository paymentMethodRepository; // 빌링키 확인 후 저장 결제수단 등록/조회
    private final MembershipCommandService membershipCommandService; // 멤버십 구독 생성(동기 직접 호출)
    private final RecurringBillingService recurringBillingService; // 재청구 결제의 대사 확정(구독 연장 로직이 체크아웃과 다름)
    private final OutboxEventRepository outboxEventRepository; // 아웃박스 이벤트 리포지토리(부수효과 발행)
    private final ObjectMapper objectMapper; // 이벤트 페이로드 JSON 직렬화

    // 단계별 트랜잭션을 프록시에 태우기 위한 자기 참조(RecurringBillingService 와 같은 이유).
    // 확정 경로는 "PG 재검증 / 락+재확인+지급" 을 서로 다른 트랜잭션 경계로 나눠야 하는데,
    // 같은 빈 안에서 그냥 호출하면 프록시를 안 타서 @Transactional 이 무시된다.
    @Autowired
    @Lazy
    private PaymentCommandService self;

    // 테스트 결제 금액(원). 0이면 실제 플랜 금액으로 결제
    @Value("${payments.test-amount:0}")
    private long testAmount;

    /**
     * 웹훅 메인 처리 로직
     * - 아임포트로부터 수신된 웹훅을 처리하는 메인 진입점
     * - 트랜잭션을 열지 않는다: 아래 4단계의 API 선재검증이 외부 HTTP 호출이라 트랜잭션 안에 두면
     *   PG 응답 시간만큼 트랜잭션이 늘어진다(4·5절). 실제 상태 변경은 applyWebhookEvent 가
     *   자기 트랜잭션 안에서 락을 잡고 수행한다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void processWebhook(HttpHeaders headers, String rawBody) {
        log.info("웹훅 처리 시작");

        // 1. 기본 검증
        if (!verifyWebhook(headers, rawBody)) {
            log.error("웹훅 기본 검증 실패");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid webhook data");
        }

        // 2. 페이로드 파싱
        PaymentWebhookEventDto event = parseWebhookPayload(rawBody);
        log.info(
                "웹훅 이벤트 파싱 완료 - merchant_uid: {}, status: {}",
                logPaymentReference(event.providerSessionId),
                event.status);

        // 3. 데이터 검증
        validateWebhookData(event);

        // 3-1. 차액(proration) 결제의 확정은 전용 확정 경로(ProrationPaymentService 의 클라 확정과 대사)가
        //       재검증·플랜 변경을 전담하므로 확인만 하고 무시한다(멱등, 200 OK).
        //       실패·취소로 닫힌 뒤에 승인된 차액은 무시하지 않는다. 화면은 이미 실패로 끝났고 대사는 PENDING 만 보므로,
        //       낸 돈을 돌려줄 기회가 이 웹훅뿐이다.
        //       실패·취소도 무시하지 않는다. 결제사 콘솔에서 취소한 결제는 이 웹훅으로만 알 수 있다.
        if (event.status == PaymentStatus.SUCCEEDED
                && event.providerSessionId.startsWith("proration_")
                && !isClosedUnpaid(paymentQueryMapper.findByProviderSessionId(event.providerSessionId))) {
            log.info(
                    "차액 결제 웹훅 수신 - 전용 확정 경로가 처리하므로 스킵합니다. merchant_uid: {}",
                    logPaymentReference(event.providerSessionId));
            return;
        }

        // 4. API 선재검증 후 전이 적용
        if (event.status == PaymentStatus.SUCCEEDED) {
            // merchant_uid로 기대 금액 조회
            Payment paymentForVerify = paymentQueryMapper.findByProviderSessionId(event.providerSessionId);
            if (paymentForVerify == null) {
                log.error("재검증을 위한 결제 조회 실패 - merchant_uid: {}", logPaymentReference(event.providerSessionId));
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "결제를 찾을 수 없습니다");
            }
            long expectedAmount = (paymentForVerify.getPrice() != null
                    ? paymentForVerify.getPrice().getAmount()
                    : 0L);
            boolean isValid = false;
            try {
                isValid =
                        paymentGateway.verifyPayment(event.providerPaymentId, event.providerSessionId, expectedAmount);
            } catch (Exception ex) {
                log.error(
                        "API 선재검증 중 예외 - imp_uid: {}, merchant_uid: {}, error: {}",
                        logPaymentReference(event.providerPaymentId),
                        logPaymentReference(event.providerSessionId),
                        ex.getClass().getSimpleName());
                isValid = false;
            }
            if (!isValid) {
                log.error(
                        "API 선재검증 실패 - imp_uid: {}, merchant_uid: {}",
                        logPaymentReference(event.providerPaymentId),
                        logPaymentReference(event.providerSessionId));
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "웹훅 재검증 실패");
            }
        } else if (event.status == PaymentStatus.FAILED || event.status == PaymentStatus.CANCELED) {
            verifyNonSuccessWebhook(event);
        }

        // 5. 결제 이벤트 처리(모든 전이는 위 선재검증 통과 후 진행)
        processPaymentEvent(event);

        log.info("웹훅 처리 완료 - merchant_uid: {}", logPaymentReference(event.providerSessionId));
    }

    /**
     * 웹훅 데이터 기본 검증
     */
    private void validateWebhookData(PaymentWebhookEventDto event) {
        if (event.providerSessionId == null || event.providerSessionId.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "merchant_uid 누락");
        }
        if (event.status == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "status 누락");
        }
        if (event.status == PaymentStatus.SUCCEEDED) {
            if (event.providerPaymentId == null || event.providerPaymentId.isBlank()) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "성공 웹훅에 imp_uid 누락");
            }
            // amount는 웹훅에 없을 수 있으므로 필수로 강제하지 않음(아임포트 가이드에 따라 API 재검증으로 대조)
        }
    }

    /**
     * 실패/취소 웹훅 재검증
     * - 웹훅 주장만으로 상태를 바꾸면 위조 요청 하나로 멀쩡한 결제가 환불로 처리될 수 있다.
     *   merchant_uid로 아임포트에 실제 상태를 역조회해 주장과 일치할 때만 전이를 허용한다.
     * - imp_uid 도 그 결제의 것이어야 한다. 웹훅 멱등키를 imp_uid 로 만들기 때문에, 다른 결제의 값을 받아주면
     *   그 결제의 진짜 웹훅이 "이미 처리됨"으로 버려진다.
     * - 조회 불가/불일치는 거부(fail-closed, SUCCEEDED 경로와 동일 정책).
     *   정상 실패건의 연체 전환은 RecurringBillingService 가 청구 실패 시 자체적으로 수행하므로
     *   여기서 거부해도 PAST_DUE 전이와 재시도(dunning)는 유실되지 않는다.
     */
    private void verifyNonSuccessWebhook(PaymentWebhookEventDto event) {
        PaymentGateway.ReconcileResult r =
                paymentGateway.findPaymentBySessionId(event.providerSessionId); // 내부에서 예외를 흡수하고 found=false 반환
        if (!r.found
                || toPaymentStatus(r.status) != event.status
                || r.providerPaymentId == null
                || !r.providerPaymentId.equals(event.providerPaymentId)) {
            log.error(
                    "웹훅 재검증 실패 - merchant_uid: {}, 웹훅 주장: {}, 아임포트 실제: {}",
                    logPaymentReference(event.providerSessionId),
                    event.status,
                    r.status);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "웹훅 재검증 실패");
        }
    }

    /**
     * 결제 이벤트 처리
     */
    private void processPaymentEvent(PaymentWebhookEventDto event) {
        // merchant_uid로 결제 조회
        Payment payment = paymentQueryMapper.findByProviderSessionId(event.providerSessionId);
        if (payment == null) {
            log.error("결제를 찾을 수 없음 - merchant_uid: {}", logPaymentReference(event.providerSessionId));
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "결제를 찾을 수 없습니다");
        }

        log.info("결제 이벤트 처리 - paymentId: {}, 현재상태: {}, 웹훅상태: {}", payment.getId(), payment.getStatus(), event.status);

        // 상태별 처리 (아임포트 권고: 웹훅 수신만으로 확정하지 말고, 성공 케이스는 API 재검증 수행)
        switch (event.status) {
            case SUCCEEDED:
                handlePaymentSuccess(payment, event);
                break;
            case FAILED:
                handlePaymentFailure(payment, event);
                break;
            case CANCELED:
                handlePaymentCancel(payment, event);
                break;
            case REFUNDED:
                handlePaymentRefund(payment, event);
                break;
            case PENDING:
                log.info("웹훅 사전 상태(PENDING) 수신 - merchant_uid: {}", logPaymentReference(event.providerSessionId));
                return;
            default:
                log.error("지원하지 않는 웹훅 상태 - status: {}", event.status);
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "지원하지 않는 상태입니다");
        }
    }

    /**
     * 결제 성공 웹훅 처리
     */
    private void handlePaymentSuccess(Payment payment, PaymentWebhookEventDto event) {
        log.info("결제 성공 웹훅 처리 - paymentId: {}", payment.getId());
        // processPaymentSuccess 대신 applyWebhookEvent를 직접 호출하여 일관성 보장
        // self 경유: processWebhook 에는 트랜잭션이 없으므로 여기서 프록시를 타야 경계가 생긴다.
        boolean confirmedNow = self.applyWebhookEvent(payment.getId(), event);
        // 이미 다른 경로가 확정한 결제여도 그대로 진행한다 — 클라 확정이나 대사가 결제수단을 남기지 못했다면
        // 뒤늦은 웹훅이 여기서 복구한다.
        finishConfirmedPayment(
                payment.getId(), payment.getUser().getId(), payment.getProviderSessionId(), confirmedNow);
    }

    /**
     * 결제 실패 웹훅 처리
     */
    private void handlePaymentFailure(Payment payment, PaymentWebhookEventDto event) {
        log.info("결제 실패 웹훅 처리 - paymentId: {}", payment.getId());
        self.applyWebhookEvent(payment.getId(), event);
    }

    /**
     * 결제 취소 웹훅 처리
     */
    private void handlePaymentCancel(Payment payment, PaymentWebhookEventDto event) {
        log.info("결제 취소 웹훅 처리 - paymentId: {}", payment.getId());
        self.applyWebhookEvent(payment.getId(), event);
    }

    /**
     * 결제 환불 웹훅 처리
     */
    private void handlePaymentRefund(Payment payment, PaymentWebhookEventDto event) {
        log.info("결제 환불 웹훅 처리 - paymentId: {}", payment.getId());
        self.applyWebhookEvent(payment.getId(), event);
    }

    /**
     * 웹훅 기본 검증
     */
    @Transactional(readOnly = true)
    public boolean verifyWebhook(HttpHeaders headers, String rawBody) {
        java.util.Map<String, String> map = new java.util.HashMap<>(); // 헤더 맵으로 변환
        headers.forEach((k, v) -> map.put(k, String.join(",", v))); // 다중값 결합
        return paymentGateway.verifyWebhookBasicValidation(rawBody, map); // 게이트웨이 위임
    }

    /**
     * 웹훅 페이로드 파싱
     * - 서명 검증 후에만 호출해야 합니다.
     */
    @Transactional(readOnly = true)
    public com.ottproject.ottbackend.dto.PaymentWebhookEventDto parseWebhookPayload(String rawBody) {
        try {
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper(); // 파서
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> body = om.readValue(rawBody, java.util.Map.class); // Map으로 파싱
            if (body == null || body.isEmpty()) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.BAD_REQUEST, "Empty webhook payload");
            }
            // Iamport 원문 키가 존재하면 내부 DTO로 수동 매핑
            if (body.containsKey("imp_uid") || body.containsKey("merchant_uid") || body.containsKey("status")) {
                com.ottproject.ottbackend.dto.PaymentWebhookEventDto dto =
                        new com.ottproject.ottbackend.dto.PaymentWebhookEventDto();
                dto.providerPaymentId = safeString(body.get("imp_uid"));
                dto.providerSessionId = safeString(body.get("merchant_uid"));
                dto.status = mapIamportStatus(safeString(body.get("status")));
                // 멱등키: 아임포트 웹훅에는 이벤트 ID가 없어 (결제, 상태) 조합으로 만든다.
                // imp_uid 단독으로 쓰면 정상적인 paid→cancelled 전이의 두 번째가 "이미 처리됨"으로 삼켜진다.
                if (dto.providerPaymentId != null && !dto.providerPaymentId.isBlank() && dto.status != null) {
                    dto.eventId = dto.providerPaymentId + ":" + dto.status.name();
                }
                java.lang.Number amt = safeNumber(body.get("amount"));
                dto.amount = (amt == null ? null : amt.longValue());
                dto.currency = safeString(body.get("currency"));
                dto.receiptUrl = safeString(body.get("receipt_url"));
                return dto;
            }
            // 내부 포맷이면 그대로 바인딩
            return om.convertValue(body, com.ottproject.ottbackend.dto.PaymentWebhookEventDto.class);
        } catch (org.springframework.web.server.ResponseStatusException ex) {
            throw ex;
        } catch (Exception e) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "Invalid webhook payload"); // 400
        }
    }

    /**
     * 역조회 상태 → 내부 결제 상태
     * - UNKNOWN 은 null 로 남긴다. 어떤 웹훅 주장과도 일치하지 않으므로 재검증이 거부된다(fail-closed).
     * - 웹훅 원문(문자열) 파싱에는 mapIamportStatus 를 쓴다. 그쪽은 게이트웨이를 거치지 않은 값이다.
     */
    private static PaymentStatus toPaymentStatus(PaymentGateway.ReconcileStatus status) {
        if (status == null) return null;
        switch (status) {
            case PAID:
                return PaymentStatus.SUCCEEDED;
            case FAILED:
                return PaymentStatus.FAILED;
            case CANCELLED:
                return PaymentStatus.CANCELED;
            case READY:
                return PaymentStatus.PENDING;
            default:
                return null; // UNKNOWN
        }
    }

    private com.ottproject.ottbackend.enums.PaymentStatus mapIamportStatus(String status) {
        if (status == null) return null;
        String s = status.trim().toLowerCase();
        switch (s) {
            case "paid":
                return com.ottproject.ottbackend.enums.PaymentStatus.SUCCEEDED;
            case "failed":
                return com.ottproject.ottbackend.enums.PaymentStatus.FAILED;
            case "cancelled":
            case "canceled":
                return com.ottproject.ottbackend.enums.PaymentStatus.CANCELED;
            case "ready":
                return com.ottproject.ottbackend.enums.PaymentStatus.PENDING;
            default:
                return null;
        }
    }

    private String safeString(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private java.lang.Number safeNumber(Object v) {
        if (v instanceof java.lang.Number) return (java.lang.Number) v;
        try {
            return v == null ? null : Long.parseLong(String.valueOf(v));
        } catch (Exception e) {
            return null;
        }
    }

    private static final String CHECKOUT_PURPOSE = "payment.checkout";
    private static final Pattern UUID_FORMAT =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    /**
     * 체크아웃 생성
     *
     * 멱등키는 필수이고, 같은 키의 재요청에는 첫 응답을 그대로 돌려준다(#191, ARCHITECTURE 6절)
     * - 예전에는 키가 선택이었고 프론트가 보내지 않아, 응답이 끊겨 다시 누르면 PENDING 결제와 PG 세션이 하나 더
     *   생겼다. 키를 보내도 중복은 409 라서 사용자는 첫 결제창 정보를 잃고 새 키로 다시 결제했다.
     * - 같은 사용자·같은 내용이면 저장해 둔 첫 응답(결제 ID·세션)을 돌려준다. 같은 키에 다른 내용이면 422,
     *   남의 키거나 응답을 남기지 않은 옛 키면 409 다 — 남의 결제 ID 와 세션을 돌려주지 않는다.
     * - 이 메서드는 트랜잭션 밖에 둔다. 동시 경합에서 진 요청은 유니크 인덱스에서 첫 요청의 커밋을 기다렸다가
     *   제약 위반으로 트랜잭션이 끝나므로, 첫 응답은 새 트랜잭션(replayCheckout)에서 읽어야 한다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PaymentCheckoutCreateSuccessResponseDto checkout(Long userId, PaymentCheckoutCreateRequestDto req) {
        if (req == null || req.planCode == null || req.planCode.isBlank()) { // 유효성 검사
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "플랜 코드가 필요합니다."); // 400
        }
        String key = requireCheckoutKey(req.idempotencyKey); // 400
        String fingerprint = checkoutFingerprint(req.planCode, req.paymentService);
        try {
            return self.createCheckout(userId, req, key, fingerprint);
        } catch (DuplicateIdempotentRequestException e) { // 동시 경합에서 진 쪽: 첫 요청은 이미 커밋됐다
            return self.replayCheckout(userId, key, fingerprint);
        }
    }

    /** 경합에서 진 요청이 첫 응답을 읽는 자리(새 트랜잭션). checkout 주석 참고. */
    @Transactional(readOnly = true)
    public PaymentCheckoutCreateSuccessResponseDto replayCheckout(Long userId, String key, String fingerprint) {
        IdempotencyKey existing = idempotencyKeyRepository
                .findByKeyValue(key)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "이미 처리된 요청입니다.")); // 409
        return replayCheckoutResponse(existing, userId, fingerprint);
    }

    private PaymentCheckoutCreateSuccessResponseDto replayCheckoutResponse(
            IdempotencyKey existing, Long userId, String fingerprint) {
        if (!CHECKOUT_PURPOSE.equals(existing.getPurpose())
                || existing.getResponseBody() == null // 응답 재생 이전에 만든 키
                || !userId.equals(existing.getUserId())) { // 남의 키
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 처리된 요청입니다."); // 409
        }
        if (!fingerprint.equals(existing.getRequestFingerprint())) { // 같은 키, 다른 내용
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "같은 요청 키로 다른 결제를 요청할 수 없습니다."); // 422
        }
        try {
            return objectMapper.readValue(existing.getResponseBody(), PaymentCheckoutCreateSuccessResponseDto.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("저장된 체크아웃 응답을 읽을 수 없습니다 - key: " + existing.getKeyValue(), e);
        }
    }

    /** 멱등키는 필수, UUID 형식(36자, 저장 컬럼 191자 이하). 저장을 시도하기 전에 거른다. */
    static String requireCheckoutKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "멱등키(idempotencyKey)가 필요합니다."); // 400
        }
        String key = raw.trim();
        if (!UUID_FORMAT.matcher(key).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "멱등키는 UUID 형식이어야 합니다."); // 400
        }
        return key;
    }

    /** 요청 지문: 결제 내용을 정하는 값(플랜, 결제 서비스)만 정규화해 SHA-256 으로 남긴다. */
    static String checkoutFingerprint(String planCode, String paymentService) {
        String service = paymentService == null ? "" : paymentService.trim().toLowerCase();
        String canonical = planCode.trim() + "|" + service;
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 을 쓸 수 없습니다.", e); // JDK 필수 알고리즘이라 일어나지 않는다
        }
    }

    /** 체크아웃 본체(트랜잭션). checkout 이 키 형식을 확인한 뒤에만 부른다. */
    @Transactional
    public PaymentCheckoutCreateSuccessResponseDto createCheckout(
            Long userId, PaymentCheckoutCreateRequestDto req, String key, String fingerprint) {
        // 결제 서비스(pg) 매핑/검증: kakao|toss|nice 만 허용
        String normalizedService =
                (req.paymentService == null ? null : req.paymentService.trim().toLowerCase());
        String mappedPg = null;
        // 카카오페이만 정기결제 채널(TCSUBSCRIP)이 있다. 토스·나이스는 공용 테스트 상점아이디에
        // 정기결제가 없어 빌링키를 발급받을 수 없으므로 단건 채널 그대로 둔다 — 그 대신 아래에서
        // 저장 결제수단을 만들지 않는다. 빌링키 없이 결제수단만 있으면 자동 청구가 영원히 거절당한다.
        if (normalizedService == null || normalizedService.isBlank()) {
            mappedPg = "kakaopay.TCSUBSCRIP"; // 기본값: 카카오 정기결제
        } else if ("kakao".equals(normalizedService)) {
            mappedPg = "kakaopay.TCSUBSCRIP";
        } else if ("toss".equals(normalizedService)) {
            mappedPg = "tosspayments";
        } else if ("nice".equals(normalizedService)) {
            mappedPg = "nice";
        } else {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "지원하지 않는 paymentService 입니다.");
        }

        log.info("결제 서비스 매핑 - mapped: {}", mappedPg);
        // 이미 이용 중인 멤버십이 있으면 결제창을 열지 않는다(#193 정책: 구독 중 재결제는 막는다).
        // 예전에는 검사가 없어 다른 탭이나 재방문으로 한 번 더 결제하면 의도하지 않은 기간 연장 결제가 됐다.
        // 플랜 변경은 차액 결제 경로(ProrationPaymentService)로 간다. 이 검사보다 먼저 결제창을 연 탭이
        // 결제를 마치는 경합은 여기서 못 막으므로, 확정 쪽 subscribe() 가 새 행 대신 기존 구독을 연장한다.
        if (subscriptionRepository
                .findActiveEffectiveByUser(userId, MembershipSubscriptionStatus.ACTIVE, LocalDateTime.now())
                .isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 이용 중인 멤버십이 있습니다. 멤버십 관리에서 확인해 주세요."); // 409
        }
        // 멱등키 선삽입: 처리를 시작하기 전에 먼저 넣어 유니크 제약이 동시 요청을 판정하게 한다.
        //
        // 예전에는 여기서 findByKeyValue 로 확인만 하고(select-then-insert), 플랜 조회·결제수단 등록·
        // PG 세션 생성·Payment 생성을 다 끝낸 뒤 맨 마지막에 키를 저장했다. 확인과 저장 사이가
        // 그만큼 벌어져 있어 동시 요청 둘 다 확인을 통과했고, PENDING 결제와 PG 세션이 두 개 생겼다
        // (막아줄 제약이 payments.provider_session_id 뿐인데 세션 ID 는 요청마다 다르게 발급된다).
        //
        // saveAndFlush 로 INSERT 를 여기서 확정시켜, 제약 위반을 이 자리에서 잡는다. 같은 키의 중복은
        // 첫 응답 재생으로 수렴한다(#191) — 키 행에 첫 응답을 남겨 두므로 결제 ID 와 PG 세션을 그대로 돌려줄 수 있다.
        //
        // 대가: 같은 키의 두 번째 요청은 첫 요청이 끝날 때까지 유니크 인덱스에서 대기한다.
        // createCheckout 은 트랜잭션 안에서 PG 세션을 만들므로 그 대기가 PG 응답 시간만큼이다.
        // 중복 요청이 결과를 알려면 기다리는 수밖에 없으므로 이는 정상 동작이다(해지 경로도 동일).
        var existingKey = idempotencyKeyRepository.findByKeyValue(key);
        if (existingKey.isPresent()) { // 빠른 경로: 이미 끝난 키
            return replayCheckoutResponse(existingKey.get(), userId, fingerprint);
        }
        IdempotencyKey claimedKey;
        try {
            claimedKey = idempotencyKeyRepository.saveAndFlush(
                    IdempotencyKey.createIdempotencyKey(key, CHECKOUT_PURPOSE, null, LocalDateTime.now()));
        } catch (DataIntegrityViolationException e) { // 동시 요청 경합에서 진 쪽 → checkout 이 새 트랜잭션에서 재생한다
            throw new DuplicateIdempotentRequestException(CHECKOUT_PURPOSE, key, e);
        }
        MembershipPlan plan = membershipPlanRepository
                .findByCode(req.planCode) // 플랜 조회
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "플랜이 존재하지 않습니다.")); // 400

        long chargeAmount = (testAmount > 0 ? testAmount : plan.getPrice().getAmount()); // 테스트금액 우선

        // 빌링키 식별자(customer_uid). 정기결제 채널로 결제창을 열 때만 넘긴다.
        //
        // 이 값은 게이트웨이가 발급하는 것이 아니라 우리가 정하는 이름이고, 게이트웨이가 실제 빌링키를
        // 여기에 1:1 로 묶어 자기 쪽에 보관한다. 그래서 사용자당 하나로 고정한다 — 재구독하면 같은
        // 자리에 새 빌링키가 덮이므로, 결제할 때마다 결제수단 행이 늘어나던 문제가 구조적으로 사라진다.
        //
        // 여기서는 결제수단을 만들지 않는다. 예전에는 이 자리에서 "temp_" + 현재시각으로 자리표를 만들어
        // 등록했는데, 결제창이 열리기도 전이라 성공 여부와 무관하게 매번 한 행씩 쌓였고(사용자 1번에 41행),
        // 무엇보다 빌링키가 묶이지 않은 값이라 자동 청구가 그걸 customer_uid 로 보내 전부 거절당했다.
        // 등록은 결제가 확정되고 빌링키 발급이 확인된 뒤에 markSucceededAndProvision 에서 한다.
        String customerUid = mappedPg.startsWith("kakaopay.TCSUBSCRIP") ? billingCustomerUid(userId) : null;

        // 결제수단은 확정 단계에서 연결한다(위 주석 참고). 여기서는 비워 둔다.
        PaymentMethod paymentMethod = null;

        // 먼저 게이트웨이에서 세션 생성
        User user = User.reference(userId);

        PaymentGateway.CheckoutSession session = paymentGateway.createCheckoutSession( // 게이트웨이 세션 생성 (prepare-only)
                user, // 사용자 정보
                plan, // 플랜 정보
                req.successUrl, // 성공 URL (웹훅/회계용 전달)
                req.cancelUrl, // 취소 URL (웹훅/회계용 전달)
                req.paymentService, // 선택 결제 서비스(프론트 SDK 매핑 용도만)
                chargeAmount // 실제 prepare 금액(테스트 시 1원 등)
                ); // 세션 반환

        // 실제 세션 ID로 Payment 생성
        Payment payment = Payment.createPendingPayment(
                user, // 사용자 FK
                plan, // 플랜 FK
                PaymentProvider.IMPORT, // IMPORT 사용
                session.sessionId, // 실제 세션 ID
                new Money(chargeAmount, plan.getPrice().getCurrency()) // Money VO 사용
                );
        payment.attachPaymentMethod(paymentMethod); // 결제수단 연결
        paymentRepository.save(payment); // 저장
        // 멱등키는 위에서 이미 선삽입했다(처리 전에 선점해야 동시 요청을 판정할 수 있다).

        PaymentCheckoutCreateSuccessResponseDto res = new PaymentCheckoutCreateSuccessResponseDto(); // 응답 DTO
        res.redirectUrl = session.redirectUrl; // prepare-only 전환 이후 null (프론트 SDK가 결제창 호출)
        res.providerSessionId = session.sessionId; // merchant_uid(세션)
        res.amount = chargeAmount; // 결제 금액(검증용)
        res.paymentId = payment.getId(); // 내부 결제 ID
        res.pg = mappedPg; // 프론트 PG 코드 전달
        res.customerUid = customerUid; // 빌링키 식별자(정기결제 채널일 때만)
        try {
            claimedKey.recordResponse(userId, fingerprint, objectMapper.writeValueAsString(res)); // 재생용 첫 응답
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("체크아웃 응답을 저장할 수 없습니다 - paymentId: " + res.paymentId, e);
        }
        return res; // 반환
    }

    /**
     * 사용자의 빌링키 식별자 — 게이트웨이가 실제 빌링키를 이 이름에 묶어 보관한다.
     *
     * 사용자당 하나로 고정한다. 시각이나 난수를 섞으면 결제할 때마다 새 이름이 생기고, 이전 이름에
     * 묶인 빌링키는 아무도 참조하지 않는 채로 게이트웨이에 남는다. 고정해 두면 재구독이 같은 자리를
     * 덮으므로 저장 결제수단도 사용자당 한 행으로 수렴한다.
     */
    private String billingCustomerUid(Long userId) {
        return "ott_billing_" + userId;
    }

    /**
     * 빌링키가 발급됐으면 저장 결제수단으로 등록한다 — 결제 확정이 끝난 뒤에 부른다.
     *
     * 발급 여부는 우리 DB 로 알 수 없다. customer_uid 는 우리가 지은 이름일 뿐이고 실제 키는 게이트웨이가
     * 들고 있으므로, 물어보는 것 말고는 확인할 방법이 없다. 그 조회가 외부 HTTP 라서 확정 트랜잭션 안에
     * 둘 수 없다(4절). 예전에는 markSucceededAndProvision 안에 있어서 payments 행 락을 쥔 채로
     * 아임포트 응답을 기다렸다.
     *
     * 미발급이면 아무것도 하지 않는다. 결제수단이 없으면 정기결제 배치가 청구 계획을 세우지 못해
     * 연체로만 표시하고 넘어가는데, 그게 빌링키 없는 값으로 매 주기 거절당하며 재시도를 소진하는 것보다 낫다.
     *
     * 확정 뒤에 실패해도 결제는 이미 SUCCEEDED 다. 뒤늦게 도착한 웹훅이 같은 자리를 다시 밟으므로
     * 그때 복구된다 — customer_uid 가 사용자당 고정이라 여러 번 불려도 결제수단 행이 늘지 않는다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 빌링키 조회가 트랜잭션 안에 들어가지 않게 한다
    public void attachBillingKeyIfIssued(Long paymentId, Long userId) {
        String customerUid = billingCustomerUid(userId);
        if (!paymentGateway.hasBillingKey(customerUid)) {
            log.info("빌링키 미발급 - 저장 결제수단을 등록하지 않는다. userId: {}, paymentId: {}", userId, paymentId);
            return;
        }
        self.registerBillingKey(paymentId, userId, customerUid); // 프록시 경유: 짧은 쓰기 트랜잭션
    }

    /**
     * 확인된 빌링키를 저장 결제수단으로 남기고 결제에 연결한다(DB 쓰기만).
     * - 발급 여부 확인은 호출자가 트랜잭션 밖에서 끝내고 들어온다.
     */
    @Transactional
    public void registerBillingKey(Long paymentId, Long userId, String customerUid) {
        Payment payment = paymentRepository.findById(paymentId).orElse(null);
        if (payment == null || payment.getPaymentMethod() != null) {
            return; // 이미 연결됨(웹훅 재전송·대사가 같은 자리를 다시 밟는다)
        }

        // customer_uid 는 사용자당 고정이라 재구독해도 같은 행을 다시 쓴다.
        PaymentMethod existing =
                paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(userId).stream()
                        .filter(pm -> customerUid.equals(pm.getProviderMethodId()))
                        .findFirst()
                        .orElse(null);
        if (existing != null) {
            payment.attachPaymentMethod(existing);
            return;
        }

        PaymentMethod pm = PaymentMethod.createPaymentMethod(
                User.reference(userId), PaymentProvider.IMPORT, PaymentMethodType.KAKAO_PAY, customerUid);
        pm.applyListingOptions(true, 100, "카카오페이 정기결제");
        paymentMethodRepository.save(pm);
        payment.attachPaymentMethod(pm);
        log.info("빌링키 확인 - 저장 결제수단 등록 완료. userId: {}, paymentId: {}", userId, paymentId);
    }

    /**
     * 웹훅 반영(멱등)
     * - 자기 트랜잭션 안에서 실행된다(processWebhook 은 트랜잭션을 열지 않는다).
     *   여기 도달하기 전에 PG 선재검증이 끝나 있으므로, 이 트랜잭션 안에는 외부 호출이 없다.
     *
     * @return 이 호출이 체크아웃 결제나 재청구, 닫힌 뒤에 승인된 차액을 성공으로 확정했으면 true
     */
    @Transactional
    public boolean applyWebhookEvent(Long paymentId, PaymentWebhookEventDto event) { // 웹훅 반영
        if (paymentId == null || event == null) { // 유효성 검사
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "잘못된 요청입니다."); // 400
        }
        if (event.eventId != null
                && !event.eventId.isBlank() // 이벤트 멱등키
                && idempotencyKeyRepository.findByKeyValue(event.eventId).isPresent()) { // 중복 확인
            return false; // 이미 처리됨
        }
        userRepository.limitLockWait("5s"); // 이 트랜잭션의 락 대기 상한. 결제 행과 뒤이은 구독 행에 함께 걸린다
        // 락을 잡고 읽는다. eventId 멱등키는 "같은 웹훅의 재전송"만 막을 뿐,
        // 웹훅과 클라 확정처럼 서로 다른 경로가 같은 결제를 동시에 확정하는 것은 막지 못한다.
        // 그 판정은 이 락과 markSucceededAndProvision 의 상태 재확인이 한다.
        Payment payment = paymentRepository
                .findByIdForUpdate(paymentId) // 결제 단건 조회(비관적 쓰기 락)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제가 존재하지 않습니다.")); // 400

        // 페이로드 재검증: 금액/통화/세션ID(가능 시) 대조
        if (event.amount != null
                && payment.getPrice() != null
                && event.amount.longValue() != payment.getPrice().getAmount()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "amount mismatch");
        }
        if (event.currency != null
                && payment.getPrice() != null
                && !event.currency.equals(payment.getPrice().getCurrency())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "currency mismatch");
        }
        if (event.providerSessionId != null
                && payment.getProviderSessionId() != null
                && !event.providerSessionId.equals(payment.getProviderSessionId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "session mismatch");
        }

        LocalDateTime ts = event.occurredAt != null ? event.occurredAt : LocalDateTime.now(); // 타임스탬프

        // 멱등키 선삽입: 위쪽 findByKeyValue 는 빠른 경로일 뿐 경합을 못 막는다(확인과 저장 사이가 벌어짐).
        // 처리 시작 전에 먼저 넣어 유니크 제약이 동시 웹훅을 판정하게 한다.
        // saveAndFlush 로 INSERT 를 여기서 확정시켜, 제약 위반을 이 자리에서 잡아 전용 예외로 좁힌다.
        // (트랜잭션은 어차피 롤백되지만, 뒤쪽 처리에서 나는 다른 제약 위반과 구분되어야 한다 —
        //  컨트롤러가 200 으로 흡수하는 것은 이 예외뿐이다.)
        if (event.eventId != null && !event.eventId.isBlank()) { // 이벤트 멱등 저장
            try {
                idempotencyKeyRepository.saveAndFlush(IdempotencyKey.createIdempotencyKey(
                        event.eventId, // 키
                        "payment.webhook", // 용도
                        null, // 응답
                        LocalDateTime.now() // 적재 시각
                        ));
            } catch (DataIntegrityViolationException e) { // 동시 웹훅 경합에서 진 쪽
                throw new DuplicateWebhookEventException(event.eventId, e);
            }
        }

        // 아임포트는 전액 환불도 cancelled 로 알린다. 이미 확정된 결제의 취소는 환불이므로 환불과 같은 처리로 모은다.
        // 취소로 처리하면 방금 환불한 결제가 CANCELED 로 덮이고, 다른 결제로 낸 구독에 해지가 예약된다.
        if (event.status == PaymentStatus.REFUNDED
                || (event.status == PaymentStatus.CANCELED
                        && (payment.getStatus() == PaymentStatus.SUCCEEDED
                                || payment.getStatus() == PaymentStatus.REFUNDED))) {
            applyRefund(
                    payment,
                    event.amount != null
                            ? event.amount.longValue()
                            : payment.getPrice().getAmount(),
                    ts,
                    ts);
            return false;
        }

        // 정기결제 재청구는 원래 구독에 반영해야 한다. 아래 분기는 체크아웃 전제라 성공이면 새 구독을 만든다
        // (applyReconcileResult 와 같은 이유).
        if (RebillMerchantUid.isRebill(payment.getProviderSessionId())
                && (event.status == PaymentStatus.SUCCEEDED
                        || event.status == PaymentStatus.FAILED
                        || event.status == PaymentStatus.CANCELED)) {
            return recurringBillingService.applyRebillWebhook(payment, event, ts);
        }

        if (event.status == PaymentStatus.SUCCEEDED) { // 성공
            if (isProration(payment)) {
                return claimLateProrationRefund(payment, event, ts);
            }
            // 공통 확정 로직으로 수렴(웹훅·클라이언트 확정·대사 배치가 동일 경로 사용, 멱등)
            return markSucceededAndProvision(payment, event.providerPaymentId, event.receiptUrl, ts);

        } else if (event.status == PaymentStatus.FAILED || event.status == PaymentStatus.CANCELED) {
            // 결제만 닫는다. 확정된 적 없는 결제라 구독에 준 것이 없고, 지금 구독은 다른 결제로 산 것이다.
            // PENDING 만 닫는 이유: 재검증한 뒤 락을 얻기 전에 다른 경로가 확정했으면 그 결과를 덮어쓰지 않는다.
            if (payment.getStatus() == PaymentStatus.PENDING) {
                if (event.status == PaymentStatus.FAILED) {
                    payment.applyGatewayFailure(ts); // 상태 + 실패 시각
                } else {
                    payment.applyGatewayCancellation(ts); // 상태 + 취소 시각
                }
            }

        } else { // 방어
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "지원하지 않는 이벤트 상태입니다."); // 400
        }
        return false;
    }

    /**
     * 실패·취소로 닫힌 뒤에 승인된 차액 — 플랜은 올리지 않고 결제 성공 기록과 전액 환불 시도만 함께 커밋한다.
     * 클라이언트 확정(ProrationPaymentService.confirmProrationPayment)이 닫힌 결제를 받았을 때와 같은 결과다.
     *
     * @return 환불 시도를 남겼으면 true, 확정 요청이 먼저 처리했으면 false
     */
    private boolean claimLateProrationRefund(Payment payment, PaymentWebhookEventDto event, LocalDateTime paidAt) {
        if (!isClosedUnpaid(payment)) {
            return false;
        }
        payment.applyGatewaySuccess(event.providerPaymentId, event.receiptUrl, paidAt);
        paymentRepository.save(payment);
        idempotencyKeyRepository.save(unappliedRefundClaim(payment.getId(), LocalDateTime.now()));
        log.warn("닫힌 차액 결제가 뒤늦게 승인됨 - 전액 환불 예정, paymentId: {}", payment.getId());
        return true;
    }

    /**
     * 환불 정책 검증 후 환불 실행
     * - 조건: 결제일로부터 7일 이내 AND 결제 후 4화 이상을 재생하지 않음
     *
     * 3단계로 쪼갠 이유 (completePayment 와 같은 형태)
     * - 예전에는 이 메서드 전체가 클래스 레벨 @Transactional 안에서 돌았다. 락 없이 findById 로 읽은 상태로
     *   "SUCCEEDED 인가"를 판정하고 곧바로 issueRefund 를 불렀으므로, 동시 요청 둘이 모두 가드를 통과하면
     *   환불 API 가 두 번 나간다. 실제로 이중 환불까지 가는지는 아임포트가 두 번째를 거절해 주느냐에 달려
     *   있어 미확인이지만, 남의 판정에 기대는 구조라는 것 자체가 결함이다.
     * - 게다가 그 PG 호출이 트랜잭션 안에 있었다(5절 위반). DB 쓰기와 외부 결제 호출이 한 트랜잭션이었다.
     * - 그래서 락만 추가하는 것은 답이 아니다. 그러면 아임포트 응답 시간 내내 payments 행 락을 쥐게 되는데
     *   9절이 "락 구간에 외부 API 호출이 들어가면 비관적 락을 쓰지 않는다"고 한다. 분리가 락의 전제다.
     *
     * 왜 클라이언트 멱등키가 아니라 결정적 키인가
     * - 클라이언트가 만든 키는 같은 문자열일 때만 충돌한다. 탭이 둘이거나 클릭마다 새 UUID 를 만드는
     *   클라이언트는 서로 다른 키를 들고 오므로 둘 다 통과해 환불 API 가 그대로 두 번 나간다.
     *   막아야 할 대상이 "같은 요청의 재전송"이 아니라 "같은 결제에 대한 두 번째 환불"이기 때문이다.
     * - 그래서 키를 paymentId 에서 결정적으로 파생한다(6절: 결제 재시도 키는 주문 식별자에서 파생한다).
     *   클라이언트가 무엇을 보내든 결제 1건당 키는 하나뿐이라 유니크 제약이 항상 판정에 걸린다.
     *   API 계약은 그대로다 — 클라이언트가 새로 보낼 것이 없다.
     * - 판정을 락이 아니라 유니크 제약에 맡기는 이유가 여기 있다. 락은 3단계의 DB 쓰기만 직렬화할 뿐,
     *   그 앞에서 이미 나가버린 issueRefund 두 번을 되돌리지 못한다. 돈이 나가는 호출을 한 번으로 묶으려면
     *   호출 전에 선점이 끝나 있어야 한다(5절: 외부 호출 전에 그 시도를 DB 에 남긴다).
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 환불 호출이 트랜잭션 안에 들어가지 않게 한다
    public void refundIfEligible(Long userId, Long paymentId) { // 환불 엔드포인트 진입점
        RefundTarget target = self.claimRefund(userId, paymentId); // 1단계: 정책 검증 + 환불권 선점(커밋됨)
        try {
            // 2단계: 트랜잭션 밖에서 환불 호출(전액 환불). 여기서 실패해도 1단계의 선점은 남는다 — 5절이
            // 요구하는 "기록 없는 호출 금지"의 대가다. 타임아웃은 실패가 아니므로 자동 재시도하지 않는다.
            PaymentGateway.RefundResult rr = paymentGateway.issueRefund(target.providerPaymentId(), target.amount());
            // 3단계: 락 + 상태 재확인 + 확정
            self.confirmRefunded(
                    paymentId, target.amount(), rr.refundedAt != null ? rr.refundedAt : LocalDateTime.now());
        } catch (ResponseStatusException e) {
            throw e; // 이미 상태/사유가 있는 예외는 그대로 전파(markSucceededAndProvision 과 같은 처리)
        } catch (Exception e) {
            log.error(
                    "환불 실패 - paymentId: {}, imp_uid: {}, error: {}",
                    paymentId,
                    logPaymentReference(target.providerPaymentId()),
                    e.getClass().getSimpleName());
            // 원인은 응답 문구가 아니라 예외에 붙인다. 전역 예외 처리기가 로그로 남긴다.
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "환불 처리 중 오류가 발생했습니다.", e);
        }
    }

    /**
     * 환불 1단계 — 정책을 검증하고 이 결제의 환불권을 선점한다.
     * - 여기서 보는 상태는 락 없는 빠른 경로다. 중복을 실제로 판정하는 것은 아래 멱등키 선삽입이고,
     *   3단계가 락을 잡고 한 번 더 확인한다.
     * @return 환불 대상(트랜잭션 밖에서 환불 API 를 부르는 데 필요한 값)
     */
    @Transactional
    public RefundTarget claimRefund(Long userId, Long paymentId) {
        Payment payment = paymentRepository
                .findById(paymentId) // 결제 단건 조회(락 없는 빠른 경로)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제가 존재하지 않습니다.")); // 400
        if (!payment.getUser().getId().equals(userId)) { // 소유자 검증
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "본인 결제만 환불할 수 있습니다."); // 403
        }
        if (payment.getStatus() != PaymentStatus.SUCCEEDED) { // 성공 결제만 환불 대상
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "환불 대상 결제가 아닙니다."); // 400
        }
        if (payment.getPaidAt() == null) { // 안전체크
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 완료 시간이 없습니다."); // 400
        }
        // 시간 조건: 7일 이내
        if (payment.getPaidAt().plusDays(7).isBefore(LocalDateTime.now())) { // 7일 초과
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "환불 가능 기간을 초과했습니다. (7일 이내만 환불 가능)"); // 400
        }
        // 시청 조건: 결제 후 4화 이상을 재생하지 않았어야 한다. 진행률은 사용자가 지우거나 되감을 수 있어 이것만으로는
        // 부족하고, 재생 기록은 아래에서 환불권을 선점한 뒤 잠그고 본다.
        int totalWatched = playerProgressReadService.sumWatchedSecondsSincePaidEpisodes(
                userId, payment.getPaidAt()); // 4화 이상 누적 시청 초 합
        if (totalWatched > 0) {
            throw playedAfterPayment(); // 400
        }
        // 환불권 선점: 정책으로 거절당한 요청이 키를 태우면 그 결제는 나중의 정당한 환불도 영구히 막힌다(키는 결제당
        // 하나뿐이고 반납 수단이 없다). 선점 뒤에 보는 재생 기록으로 거절할 때는 예외가 이 트랜잭션과 함께 키를 되돌린다.
        String refundKey = refundIdempotencyKey(paymentId);
        if (idempotencyKeyRepository.findByKeyValue(refundKey).isPresent()) { // 빠른 경로: 이미 선점된 환불
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 처리 중이거나 처리된 환불 요청입니다."); // 409
        }
        try {
            // saveAndFlush 로 INSERT 를 여기서 확정시켜, 제약 위반을 이 자리에서 잡는다(checkout 과 같은 형태).
            // CLAIMED 로 넣는다: 이 키는 게이트웨이 호출 전에 커밋되므로 아직 환불이 나갔는지 모른다.
            // 호출이 예외로 끝나 확정되지 못한 키는 대사 배치가 역조회해 풀거나 확정한다.
            idempotencyKeyRepository.saveAndFlush(IdempotencyKey.createClaimedIdempotencyKey(
                    refundKey, // 키(paymentId 파생)
                    REFUND_KEY_PURPOSE, // 용도
                    LocalDateTime.now() // 선점 시각
                    ));
        } catch (DataIntegrityViolationException e) { // 동시 요청 경합에서 진 쪽
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 처리 중이거나 처리된 환불 요청입니다.", e); // 409(빠른 경로와 같은 응답)
        }
        // 재생 주소 발급(PaidPlaybackService.record)과 같은 행을 잠근다. 발급이 먼저면 여기서 거절되고, 여기가 먼저면
        // 발급 쪽이 커밋된 선점을 보고 거절한다. 락은 이 트랜잭션이 끝나면 풀려 환불 호출 동안 재생을 붙잡지 않는다.
        userRepository.limitLockWait("5s");
        paidPlaybackRepository.createIfAbsent(userId);
        if (paidPlaybackRepository
                .findByUserIdForUpdate(userId)
                .filter(playback -> playback.isPlayedSince(payment.getPaidAt()))
                .isPresent()) {
            throw playedAfterPayment(); // 400
        }
        return RefundTarget.of(payment);
    }

    private static ResponseStatusException playedAfterPayment() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 후 4화 이상을 재생한 경우 환불이 불가합니다.");
    }

    /**
     * 환불 3단계 — 결제 행을 잠그고 상태를 다시 확인한 뒤 환불을 확정한다.
     * - 이 트랜잭션 안에는 외부 호출이 없다. 환불 API 는 호출자가 트랜잭션 밖에서 끝내고 들어온다(9절).
     *
     * 이 락이 무엇을 막고 무엇을 막지 않는지
     * - 환불 API 경로의 중복은 이 락이 아니라 1단계의 결정적 멱등키가 막는다. 락은 PG 호출 뒤에 걸리므로
     *   이미 나간 호출을 되돌리지 못한다.
     * - 남는 경쟁 상대는 환불 웹훅(applyWebhookEvent)이다. 그쪽은 환불 멱등키를 지나지 않으므로 두 경로를
     *   직렬화하는 것은 payments 행 락뿐이다. 락이 없으면 둘 다 "아직 환불 전"으로 보고 구독 기간을 두 번 뺀다.
     */
    @Transactional
    public void confirmRefunded(Long paymentId, long refundedAmount, LocalDateTime refundedAt) {
        userRepository.limitLockWait("5s");
        Payment payment = paymentRepository
                .findByIdForUpdate(paymentId) // 락을 잡고 최신 상태로 다시 읽는다
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제가 존재하지 않습니다.")); // 400
        // ⚠ applyRefund 의 "이미 REFUNDED 면 return" 가드보다 앞에서 전이해야 한다. 뒤에 두면 환불 웹훅이 먼저
        // 도착한 결제의 키가 영원히 CLAIMED 로 남아 대사 배치가 매번 게이트웨이를 역조회한다.
        idempotencyKeyRepository
                .findByKeyValue(refundIdempotencyKey(paymentId))
                .ifPresent(IdempotencyKey::markConfirmed);
        applyRefund(payment, refundedAmount, refundedAt, LocalDateTime.now());
    }

    /**
     * 환불 반영(공통) — 결제를 REFUNDED 로 바꾸고, 그 결제가 구독에 준 것만 되돌린다.
     * - 구독에는 다른 결제로 낸 기간이 함께 들어 있을 수 있다. 통째로 해지하면 환불하지 않은 결제의 기간까지 사라진다.
     * - 기간을 준 결제(체크아웃·재청구): 그 결제의 플랜 기간만큼 뺀다. 남는 기간이 없으면 즉시 해지한다.
     * - 차액 결제: 기간은 그대로 두고 올리기 전 플랜으로 되돌린다. 차액 뒤에 낸 다른 결제가 있으면 플랜도 그대로 두고,
     *   그 결제까지 환불될 때 되돌린다.
     * - 구독에 반영하지 않은 결제(UNAPPLIED_REFUND_PURPOSE)는 되돌릴 것이 없어 제외한다.
     * - 확정된 적 없는 결제(SUCCEEDED 가 아님)는 구독에 준 것이 없으므로 결제 상태만 바꾼다.
     *
     * 호출자는 payments 행을 잠근 채로 들어와야 한다. 환불 통지는 API 확정·웹훅·대사로 여러 번 오고, 한 번만 빼는
     * 근거가 이 락과 아래 REFUNDED 가드다.
     */
    private void applyRefund(Payment payment, long refundedAmount, LocalDateTime refundedAt, LocalDateTime now) {
        if (payment.getStatus() == PaymentStatus.REFUNDED) { // 이미 반영됨
            return;
        }
        boolean provisioned = payment.getStatus() == PaymentStatus.SUCCEEDED && !isUnapplied(payment.getId());
        payment.applyGatewayRefund(refundedAmount, refundedAt); // 상태 + 환불 금액 + 환불 시각
        paymentRepository.save(payment);
        if (provisioned) {
            findSubscriptionPaidBy(payment, now).ifPresent(sub -> {
                if (isProration(payment)) {
                    revertProrationUpgrade(payment, sub);
                } else {
                    deductRefundedPeriod(payment, sub, now);
                }
                revertEarlierUpgrades(payment, sub);
            });
        }
        log.info(
                "환불 성공 - paymentId: {}, imp_uid: {}",
                payment.getId(),
                logPaymentReference(payment.getProviderPaymentId()));
    }

    /**
     * 이 결제가 반영된 구독을 잠그고 읽는다. 재청구는 merchant_uid 가 구독을 가리키고, 나머지는 현재 유효한 구독이다.
     * 차액은 기간이 끝나 자동 청구를 기다리는 구독(갱신 전, 연체)도 찾는다. 플랜을 되돌리지 않으면 다음 청구가 올린 플랜의
     * 요금으로 나간다. 기간을 준 결제는 이미 끝난 기간에서 뺄 것이 없어 찾지 않는다.
     */
    private Optional<MembershipSubscription> findSubscriptionPaidBy(Payment payment, LocalDateTime now) {
        Long billedSubscriptionId = RebillMerchantUid.subscriptionIdOf(payment.getProviderSessionId());
        if (billedSubscriptionId != null) {
            return subscriptionRepository
                    .findByIdForUpdateWaiting(billedSubscriptionId)
                    .filter(sub -> sub.getStatus() == MembershipSubscriptionStatus.ACTIVE
                            || sub.getStatus() == MembershipSubscriptionStatus.PAST_DUE);
        }
        Long userId = payment.getUser().getId();
        Optional<MembershipSubscription> effective = subscriptionRepository.findActiveEffectiveByUserForUpdate(
                userId, MembershipSubscriptionStatus.ACTIVE, now);
        if (effective.isPresent() || !isProration(payment)) {
            return effective;
        }
        return subscriptionRepository
                .findTopByUser_IdOrderByStartAtDesc(userId)
                .filter(MembershipSubscription::isAutoBillable);
    }

    private void deductRefundedPeriod(Payment payment, MembershipSubscription sub, LocalDateTime now) {
        LocalDateTime remainingEnd = sub.getEndAt() == null
                ? null
                : sub.endAtMovedBy(-payment.getMembershipPlan().getPeriodMonths());
        if (remainingEnd != null && remainingEnd.isAfter(now)) {
            sub.shortenTo(remainingEnd);
            log.info("환불로 구독 기간 차감 - subscriptionId: {}, paymentId: {}", sub.getId(), payment.getId());
        } else { // 남는 기간이 없다(무기한 구독은 뺄 기간을 정의할 수 없어 함께 해지한다)
            sub.applyImmediateCancellation(now); // 즉시 해지 + 해지 시각 + 자동갱신 중단
            log.info("환불로 구독 해지 - subscriptionId: {}, paymentId: {}", sub.getId(), payment.getId());
        }
        subscriptionRepository.save(sub);
    }

    private void revertProrationUpgrade(Payment payment, MembershipSubscription sub) {
        Optional<MembershipPlan> previous = previousPlanCodeOf(payment).flatMap(membershipPlanRepository::findByCode);
        if (previous.isEmpty()) { // 돈은 이미 돌려줬으므로 환불 확정은 막지 않고, 사람이 플랜을 맞추도록 남긴다
            log.error("차액 환불 - 되돌릴 플랜을 찾을 수 없음, paymentId: {}, subscriptionId: {}", payment.getId(), sub.getId());
            return;
        }
        if (sub.getMembershipPlan().getPrice().getAmount()
                <= previous.get().getPrice().getAmount()) {
            return; // 그사이 더 낮은 플랜으로 바뀌었다. 되돌리면 환불이 플랜을 올리게 된다
        }
        // 차액 뒤에 성공한 갱신·새 결제·다른 차액은 이 차액과 별개로 낸 돈이라, 플랜을 낮추면 그 결제로 산 것이 사라진다.
        // 재청구는 차액 뒤에 시작했으면 올린 플랜 요금으로 나간 것이라 결과를 몰라도 센다(먼저 시작했으면 언제 성공했든 올리기 전
        // 요금이다).
        boolean paidAgain =
                paymentRepository
                        .findSucceededOrRebillingAfter(payment.getUser().getId(), payment.getPaidAt())
                        .stream()
                        .anyMatch(later -> !isUnapplied(later.getId()));
        if (paidAgain) {
            log.info("차액 환불 - 이후 결제가 있어 플랜 유지, subscriptionId: {}, paymentId: {}", sub.getId(), payment.getId());
            return;
        }
        sub.changePlanTo(previous.get());
        subscriptionRepository.save(sub);
        log.info("차액 환불로 플랜 되돌림 - subscriptionId: {}, paymentId: {}", sub.getId(), payment.getId());
    }

    /** 먼저 환불했지만 이번에 환불한 결제 때문에 플랜을 유지했던 차액을 다시 판정한다. 남은 근거가 없으면 그때 되돌린다. */
    private void revertEarlierUpgrades(Payment refunded, MembershipSubscription sub) {
        if (sub.getStatus() == MembershipSubscriptionStatus.CANCELED) {
            return; // 남은 기간이 없다
        }
        paymentRepository.findRefundedProrations(refunded.getUser().getId()).stream()
                .filter(earlier -> !earlier.getId().equals(refunded.getId()) && !isUnapplied(earlier.getId()))
                .forEach(earlier -> revertProrationUpgrade(earlier, sub));
    }

    /** 차액 결제 메타데이터에 남긴 올리기 전 플랜 코드(ProrationPaymentService 가 결제창을 열 때 기록한다). */
    private Optional<String> previousPlanCodeOf(Payment payment) {
        try {
            return Optional.ofNullable(payment.getMetadata())
                    .map(metadata ->
                            readMetadata(metadata).path("currentPlanCode").asText(null));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private JsonNode readMetadata(String metadata) {
        try {
            return objectMapper.readTree(metadata);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("결제 메타데이터를 읽을 수 없습니다.", e);
        }
    }

    /** 플랜 업그레이드 차액 결제인지 판별한다. 이 결제는 구독 기간을 주지 않는다. */
    static boolean isProration(Payment payment) {
        return payment.getProviderSessionId() != null
                && payment.getProviderSessionId().startsWith("proration_");
    }

    /** 확정되지 않은 채 실패·취소로 닫힌 결제인가. 결제사는 이런 결제도 뒤늦게 승인할 수 있다. */
    static boolean isClosedUnpaid(Payment payment) {
        return payment != null
                && (payment.getStatus() == PaymentStatus.FAILED || payment.getStatus() == PaymentStatus.CANCELED);
    }

    /**
     * 환불 대상 — 트랜잭션 밖에서 환불 API 를 부르기 위해 결제에서 뽑아둔 값들.
     * - 트랜잭션이 닫힌 뒤에 쓰이므로 엔티티를 그대로 들고 나가지 않는다(지연 로딩 필드 접근 방지).
     */
    public record RefundTarget(String providerPaymentId, String providerSessionId, long amount) {
        static RefundTarget of(Payment payment) {
            return new RefundTarget(
                    payment.getProviderPaymentId(),
                    payment.getProviderSessionId(),
                    payment.getPrice().getAmount());
        }
    }

    /**
     * 환불 멱등키 — 결제 1건당 정확히 하나.
     * - 클라이언트 입력이 아니라 paymentId 에서 결정적으로 파생한다. 재시도할 때마다 새 UUID 를 만들면
     *   충돌하지 않아 아무것도 막지 못한다(6절).
     */
    static String refundIdempotencyKey(Long paymentId) {
        return REFUND_KEY_PURPOSE + ":" + paymentId;
    }

    /** 환불 멱등키의 용도 값. 대사 배치가 이 값으로 대상을 좁힌다. */
    public static final String REFUND_KEY_PURPOSE = "payment.refund";

    /**
     * 구독에 반영하지 않은 결제(차액 이중 납부, 구독 종료 뒤 낸 차액, 닫힌 뒤에 승인된 차액, 이용 중인 멤버십과 다른 플랜의
     * 결제, 자동 청구와 직접 결제가 겹쳐 늦게 확정된 쪽) 환불의 용도 값.
     * 키 값은 사용자 환불과 같은 규칙(결제당 하나)이라 둘 중 하나만 나가고, 용도로 갈리는 것은 뒤처리다: 구독을 바꾸지 않고,
     * 환불이 나가지 않았으면 대사가 선점을 푸는 대신 다시 환불한다. 문자열은 idempotency_keys 에 저장되는 값이라, 바꾸면 이미
     * 커밋된 시도를 대사가 찾지 못한다.
     */
    public static final String UNAPPLIED_REFUND_PURPOSE = "payment.refund.duplicate-proration";

    /** 반영하지 않은 결제의 환불 시도. 결제 확정과 같은 트랜잭션에서 저장하고, 커밋된 뒤 refundUnapplied 를 부른다. */
    static IdempotencyKey unappliedRefundClaim(Long paymentId, LocalDateTime now) {
        return IdempotencyKey.createClaimedIdempotencyKey(
                refundIdempotencyKey(paymentId), UNAPPLIED_REFUND_PURPOSE, now);
    }

    static boolean isUnappliedRefund(IdempotencyKey key) {
        return UNAPPLIED_REFUND_PURPOSE.equals(key.getPurpose());
    }

    /** 확정했지만 구독에 반영하지 않아 환불하는(또는 이미 환불한) 결제인가. 결제 상태만으로는 알 수 없다. */
    private boolean isUnapplied(Long paymentId) {
        return idempotencyKeyRepository
                .findByKeyValue(refundIdempotencyKey(paymentId))
                .filter(PaymentCommandService::isUnappliedRefund)
                .isPresent();
    }

    /**
     * 반영하지 않은 결제의 환불 실행 — 환불 시도(unappliedRefundClaim)가 커밋된 뒤에만 부른다.
     * - 예외가 나면 시도는 CLAIMED 로 남고, 환불 선점 대사가 역조회한 뒤 다시 부르거나 확정한다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 환불 호출이 트랜잭션 안에 들어가지 않게 한다
    public void refundUnapplied(Long paymentId) {
        RefundTarget target = self.loadRefundTarget(paymentId);
        PaymentGateway.RefundResult rr = paymentGateway.issueRefund(target.providerPaymentId(), target.amount());
        self.confirmRefunded(paymentId, target.amount(), rr.refundedAt != null ? rr.refundedAt : LocalDateTime.now());
    }

    /**
     * 환불 선점 대사 — 확정되지 못한 선점 1건을 게이트웨이에 역조회해 해제하거나 확정한다.
     *
     * 왜 이 경로가 필요한가
     * - 1단계의 선점은 커밋되고 2단계의 게이트웨이 호출은 트랜잭션 밖이라, 호출이 예외로 끝나면
     *   키만 남는다. 키에는 TTL 도 반납 경로도 없어 그 결제는 API 로 다시 환불할 수 없었다.
     * - 그렇다고 실패를 곧바로 "환불 안 나감"으로 볼 수는 없다. 타임아웃은 나갔을 수도 있어서,
     *   풀어주면 이중 환불이 된다. 그래서 푸는 판단을 게이트웨이 역조회에 맡긴다.
     * - 반영하지 않은 결제의 환불(UNAPPLIED_REFUND_PURPOSE)은 환불이 나가지 않았으면 풀지 않고 다시 환불한다.
     *
     * @return 선점을 정리했으면 true(해제·재환불·확정), 판정 불가로 그대로 두었으면 false
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 아래 역조회가 외부 호출이라 트랜잭션 밖에 둔다(9절)
    public boolean reconcileRefundClaim(String refundKeyValue) {
        Long paymentId = paymentIdFromRefundKey(refundKeyValue);
        if (paymentId == null) {
            log.warn("환불 선점 대사 건너뜀 - 키 형식 불일치");
            return false;
        }
        RefundTarget target = self.loadRefundTarget(paymentId); // 1단계: 역조회에 필요한 값만 뽑는다
        if (target == null || target.providerPaymentId() == null) {
            log.warn("환불 선점 대사 건너뜀 - 역조회할 imp_uid 없음, paymentId: {}", paymentId);
            return false;
        }
        // 2단계: 트랜잭션 밖에서 환불 여부 역조회
        PaymentGateway.RefundStatus status =
                paymentGateway.findRefundStatus(target.providerPaymentId(), target.providerSessionId());
        switch (status) {
            case NOT_REFUNDED -> {
                if (isUnapplied(paymentId)) {
                    // 반영하지 않은 결제의 환불은 서비스가 돌려주기로 한 돈이라 다시 요청할 사용자가 없다. 풀지 않고 여기서 다시 환불한다.
                    // 또 실패하면 예외로 빠져 판정 불가로 세어지고, 선점이 남아 다음 주기가 이어받는다.
                    self.refundUnapplied(paymentId);
                    return true;
                }
                // 환불이 나가지 않았음이 확인됐다 → 선점을 지워 재환불을 열어준다.
                // 상태로 남기지 않고 행을 지우는 이유: key_value 유니크 제약과 claimRefund 의 빠른 경로가
                // 상태를 보지 않으므로, 행이 남아 있으면 어떤 상태값이든 재환불이 그대로 막힌다.
                self.releaseRefundClaim(refundKeyValue);
                log.info(
                        "환불 선점 해제 - paymentId: {}, imp_uid: {}",
                        paymentId,
                        logPaymentReference(target.providerPaymentId()));
                return true;
            }
            case REFUNDED -> {
                // 환불은 실제로 나갔는데 확정만 못 했다 → 정상 3단계와 같은 후처리로 수렴시킨다.
                self.confirmRefunded(paymentId, target.amount(), LocalDateTime.now());
                log.info(
                        "환불 선점 확정 - paymentId: {}, imp_uid: {}",
                        paymentId,
                        logPaymentReference(target.providerPaymentId()));
                return true;
            }
            default -> {
                log.warn(
                        "환불 선점 판정 불가 - 선점 유지, paymentId: {}, imp_uid: {}",
                        paymentId,
                        logPaymentReference(target.providerPaymentId()));
                return false;
            }
        }
    }

    /**
     * 환불 선점 대사 1단계 — 역조회에 필요한 값만 뽑는다(트랜잭션 밖에서 쓰이므로 엔티티를 들고 나가지 않는다).
     * @return 결제가 없으면 null
     */
    @Transactional(readOnly = true)
    public RefundTarget loadRefundTarget(Long paymentId) {
        return paymentRepository.findById(paymentId).map(RefundTarget::of).orElse(null);
    }

    /**
     * 환불 선점 해제 — 멱등키 행을 지운다.
     * - CLAIMED 인 동안에만 지운다. 역조회와 이 트랜잭션 사이에 웹훅이나 다른 경로가 확정을 끝냈다면
     *   그 키는 확정된 환불의 키이므로 지우면 안 된다.
     */
    @Transactional
    public void releaseRefundClaim(String refundKeyValue) {
        idempotencyKeyRepository
                .findByKeyValue(refundKeyValue)
                .filter(k -> k.getStatus() == IdempotencyKeyStatus.CLAIMED)
                .ifPresent(idempotencyKeyRepository::delete);
    }

    /**
     * 환불 멱등키에서 결제 식별자를 되뽑는다.
     * @return 형식이 맞지 않으면 null
     */
    private static Long paymentIdFromRefundKey(String refundKeyValue) {
        String prefix = REFUND_KEY_PURPOSE + ":";
        if (refundKeyValue == null || !refundKeyValue.startsWith(prefix)) {
            return null;
        }
        try {
            return Long.valueOf(refundKeyValue.substring(prefix.length()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 결제 성공 확정 + 멤버십 지급 (공통 확정 로직)
     * - 웹훅 / 클라이언트 확정 / 대사 배치가 모두 이 메서드로 수렴한다.
     * - 멱등: 이미 확정된 결제(SUCCEEDED, 그 뒤 환불된 REFUNDED)면 아무 것도 하지 않아 중복 지급을 방지한다.
     * - 이용 중인 멤버십과 다른 플랜의 결제이거나, 결제창이 열린 사이 자동 청구가 같은 기간을 냈으면 구독에 반영하지 않고 전액
     *   환불 시도만 함께 커밋한다. 환불 호출은 호출자가 커밋 뒤에 finishConfirmedPayment 로 한다.
     *
     * ⚠ 호출자는 반드시 payments 행을 잠근 채로 들어와야 한다(findByIdForUpdate).
     * - 아래 가드는 "조회 후 분기"라, 잠그지 않고 읽은 상태로 판정하면 동시 요청 둘 다 통과한다.
     *   락이 없으면 이 메서드는 멱등하지 않다. 락을 잡는 자리는 confirmSucceeded 와 applyWebhookEvent 다.
     *
     * @return 이 호출이 확정했으면 true, 이미 확정된 결제라 아무것도 하지 않았으면 false
     */
    private boolean markSucceededAndProvision(
            Payment payment, String providerPaymentId, String receiptUrl, LocalDateTime paidAt) {
        // 이미 확정됨(멱등, 락 아래에서 재확인된 상태). REFUNDED 도 본다: 승인을 확인한 뒤 락을 얻기 전에 다른 경로가
        // 확정과 환불까지 끝냈을 수 있다.
        if (payment.getStatus() == PaymentStatus.SUCCEEDED || payment.getStatus() == PaymentStatus.REFUNDED) {
            return false; // 재지급 방지
        }
        // 상태·결제시각·완료시각·외부 결제 ID 를 한 번에 확정(영수증은 있을 때만 갱신 — 클라 경로는 null일 수 있음)
        payment.applyGatewaySuccess(providerPaymentId, receiptUrl, paidAt);
        paymentRepository.save(payment); // 저장
        log.info(
                "결제 SUCCEEDED 확정 - paymentId: {}, imp_uid: {}",
                payment.getId(),
                logPaymentReference(providerPaymentId));

        // 저장 결제수단은 여기서 만들지 않는다. 빌링키 발급 여부를 게이트웨이에 물어봐야 알 수 있는데
        // 그건 외부 HTTP 라서 이 트랜잭션 안에 들어올 수 없다(4절). 호출자가 확정 직후에
        // attachBillingKeyIfIssued 로 처리한다.
        //
        // 결제수단 type/brand 를 fetchPaymentDetails(imp_uid) 로 확정하던 블록도 여기서 걷어냈다.
        // 그 조회는 샌드박스 결제에 대해 항상 404 라서 성공한 적이 없고(실측), merchant_uid 역조회로
        // 폴백해도 카카오 샌드박스가 pay_method 를 "point" 로 돌려줘 CARD/UNKNOWN 으로 잘못 매핑된다.
        // 정기결제 채널은 카카오뿐이므로 등록 시점에 이미 아는 값(KAKAO_PAY)이 더 정확하다.

        // 멤버십 구독 생성(동기·직접 호출): 실패 시 예외를 전파해 결제 확정과 함께 롤백하고 원인을 응답에 노출한다.
        // (과거: 이벤트 발행 + 리스너의 블랭킷 catch로 구독 생성 실패가 조용히 묻혀 결제만 SUCCEEDED로 남았음)
        try {
            MembershipSubscribeRequestDto subscribeDto = new MembershipSubscribeRequestDto();
            subscribeDto.planCode = payment.getMembershipPlan().getCode();
            if (isAlreadyPaidByRebill(payment)
                    || !membershipCommandService.subscribe(payment.getUser().getId(), subscribeDto)) {
                idempotencyKeyRepository.save(unappliedRefundClaim(payment.getId(), LocalDateTime.now()));
                log.warn(
                        "이용 중인 멤버십에 반영할 수 없는 결제 - 전액 환불 예정, userId: {}, paymentId: {}",
                        payment.getUser().getId(),
                        payment.getId());
                return true; // 영수증 이벤트는 남기지 않는다
            }
            log.info(
                    "멤버십 구독 생성 완료 - userId: {}, planCode: {}", payment.getUser().getId(), subscribeDto.planCode);
        } catch (ResponseStatusException e) {
            throw e; // 이미 상태/사유가 있는 예외는 그대로 전파
        } catch (Exception e) {
            log.error(
                    "멤버십 구독 생성 실패 - paymentId: {}, error: {}",
                    payment.getId(),
                    e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "멤버십 구독 생성 실패", e);
        }

        // [Kafka/Outbox] 결제 확정과 "같은 트랜잭션"으로 부수효과 이벤트를 아웃박스에 적재한다.
        // - 3경로(클라 확정/웹훅/재조정 배치)가 모두 이 메서드로 수렴하고 상단 멱등 가드(SUCCEEDED면 return)가 있어 정확히 1회만 적재된다.
        // - 실제 카프카 발행은 OutboxPublisher(폴링)가 담당하므로, 브로커 장애가 결제 확정을 막지 않는다.
        try {
            OutboxEvent outbox = paymentSucceededEvent(payment, objectMapper);
            outboxEventRepository.save(outbox);
            log.info("아웃박스 적재 완료 - eventId: {}, paymentId: {}", outbox.getEventId(), payment.getId());
        } catch (Exception e) {
            // 아웃박스 적재는 결제 확정과 원자적이어야 한다(부수효과 유실 방지). 실패 시 함께 롤백 → 웹훅/배치 경로에서 재적재된다.
            log.error(
                    "아웃박스 이벤트 적재 실패 - paymentId: {}, error: {}",
                    payment.getId(),
                    e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "아웃박스 이벤트 적재 실패", e);
        }
        return true;
    }

    /** 결제 성공 이벤트(영수증 메일 등). 결제를 확정하고 구독에 반영하는 트랜잭션에서 저장한다. 재청구 확정도 쓴다. */
    static OutboxEvent paymentSucceededEvent(Payment payment, ObjectMapper objectMapper)
            throws JsonProcessingException {
        PaymentSucceededEventDto evt = new PaymentSucceededEventDto(
                UUID.randomUUID().toString(), // 이벤트 고유 식별자(컨슈머 멱등 키)
                payment.getId(),
                payment.getUser().getId(),
                payment.getMembershipPlan().getCode(),
                payment.getPrice() != null ? payment.getPrice().getAmount() : null,
                payment.getPaidAt());
        return OutboxEvent.create(
                "Payment", // aggregateType
                String.valueOf(payment.getId()), // aggregateId
                "PaymentSucceeded", // eventType
                "payment.succeeded", // topic
                evt.getEventId(), // eventId
                objectMapper.writeValueAsString(evt), // payload(JSON)
                LocalDateTime.now() // 적재 시각
                );
    }

    /**
     * 결제창을 연 뒤에 자동 청구가 승인돼, 이 결제가 사려던 기간을 이미 냈는가.
     * - 이용 중에는 결제창을 열 수 없다. 자동 청구로 낸 기간 안에 만든 결제라면, 만들 때는 그 청구의 결과를 몰랐던 것이다.
     * - 유예 중에 승인된 재청구의 기간은 결제 시각이 아니라 그 전 종료 시각에 이어진다. 결제 시각부터 세면 기간이 끝난 뒤 연
     *   결제창까지 이미 낸 것으로 보므로 유예 시간만큼 뺀다. 그만큼 일찍 끊어도, 이용 중에는 결제창을 열 수 없어 놓치지 않는다.
     * - 사용자 행을 먼저 잠근다. 재청구 확정(RecurringBillingService)도 같은 행을 잠가, 둘이 동시에 확정돼도 하나만 반영된다.
     */
    private boolean isAlreadyPaidByRebill(Payment payment) {
        Long userId = payment.getUser().getId();
        userRepository.findByIdForUpdate(userId);
        if (subscriptionRepository
                .findActiveEffectiveByUserForUpdate(userId, MembershipSubscriptionStatus.ACTIVE, LocalDateTime.now())
                .isEmpty()) {
            return false;
        }
        return paymentRepository.findByUser_IdAndStatus(userId, PaymentStatus.SUCCEEDED).stream()
                .filter(paid -> RebillMerchantUid.isRebill(paid.getProviderSessionId()))
                .filter(paid -> paid.getPaidAt()
                        .plusMonths(paid.getMembershipPlan().getPeriodMonths())
                        .minus(MembershipSubscription.RENEWAL_GRACE)
                        .isAfter(payment.getCreatedAt()))
                .anyMatch(paid -> !isUnapplied(paid.getId()));
    }

    /**
     * 확정된 결제의 마무리 — 세 확정 경로가 확정 트랜잭션이 닫힌 뒤에 부른다(둘 다 외부 호출이다).
     * - 구독에 반영한 결제: 빌링키를 확인해 저장 결제수단으로 등록한다. 재청구는 청구할 때 이미 결제수단을 들고 있어 할 일이 없다.
     * - 반영하지 않은 결제: 확정한 쪽만 환불을 부른다. 실패인지 결과를 모르는 것인지 여기서 가릴 수 없으므로, 예외가 나면
     *   커밋된 시도를 환불 선점 대사가 이어받는다.
     *
     * @return 구독에 반영한 결제면 true
     */
    private boolean finishConfirmedPayment(Long paymentId, Long userId, String merchantUid, boolean confirmedNow) {
        if (!isUnapplied(paymentId)) {
            if (!RebillMerchantUid.isRebill(merchantUid)) {
                self.attachBillingKeyIfIssued(paymentId, userId);
            }
            return true;
        }
        if (confirmedNow) {
            try {
                self.refundUnapplied(paymentId);
            } catch (Exception e) {
                log.warn(
                        "반영하지 않은 결제의 환불 미확정 - 대사가 이어받음, paymentId: {}, error: {}",
                        paymentId,
                        e.getClass().getSimpleName());
            }
        }
        return false;
    }

    /** 구독에 반영하지 않은 결제의 확정 응답. 환불이 끝났는지는 모를 수 있으므로 끝났다고 쓰지 않는다. */
    private static ResponseStatusException unappliedPaymentException() {
        return new ResponseStatusException(
                HttpStatus.CONFLICT, "이미 이용 중인 멤버십이 있어 이번 결제는 멤버십에 반영하지 않았습니다. 결제 금액은 전액 환불됩니다."); // 409
    }

    /**
     * 클라이언트 결제 확정(동기 경로) — 현업 표준 이중 확인의 "포그라운드" 경로
     * - 결제창 성공 콜백에서 imp_uid를 받아 아임포트 API로 재검증한 뒤 즉시 확정/지급한다.
     * - 웹훅이 도달하지 않아도 멤버십이 활성화되도록 하는 주 경로(웹훅/배치는 백업 안전망).
     * - 멱등: 이미 SUCCEEDED면 재검증 없이 성공으로 간주한다.
     * - 구독에 반영하지 않고 환불하는 결제면, 어느 경로가 먼저 확정했든 409 로 알린다.
     *
     * 3단계로 쪼갠 이유
     * - 예전에는 이 메서드 전체가 한 트랜잭션이었고, 락 없이 읽은 상태로 멱등 가드를 통과한 뒤
     *   PG 재검증을 부르고 확정했다. 가드를 통과한 시점과 확정하는 시점 사이가 PortOne 응답 시간만큼
     *   벌어져 있어서, 그 사이에 웹훅이 먼저 확정을 끝내도 이 경로는 자기가 아까 내린 결론대로 또 지급했다.
     *   결제 1건에 구독 2건·아웃박스 2건이 생기고 영수증 메일이 2통 나갔다.
     * - 그렇다고 처음부터 락을 잡으면 PG 응답을 기다리는 내내 payments 행 락을 쥐게 된다(9절이 금지).
     *   그래서 재검증은 트랜잭션 밖에서 끝내고, 확정만 짧은 트랜잭션 안에서 락을 잡고 한다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // PG 재검증이 트랜잭션 안에 들어가지 않게 한다
    public void completePayment(Long userId, Long paymentId, String impUid) {
        CompletionTarget target = self.prepareCompletion(userId, paymentId); // 1단계: 소유자 검증 + 빠른 가드
        if (target == null) { // 이미 확정됨(멱등)
            return;
        }
        if (impUid == null || impUid.isBlank()) { // imp_uid 필수
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "imp_uid가 필요합니다."); // 400
        }
        // 2단계: 트랜잭션 밖에서 PG 재검증(클라 응답 자체는 신뢰하지 않음)
        boolean valid = paymentGateway.verifyPayment(impUid, target.providerSessionId(), target.expectedAmount());
        if (!valid) { // 재검증 실패
            if (isUnapplied(paymentId)) { // 재검증 직전에 다른 경로가 환불까지 끝내, 결제사가 취소로 답했다
                throw unappliedPaymentException();
            }
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 검증에 실패했습니다. (PG 재검증 불일치)"); // 400
        }
        // 3단계: 락 + 상태 재확인 + 지급
        boolean confirmedNow = self.confirmSucceeded(paymentId, impUid, null, LocalDateTime.now());
        // 4단계: 빌링키 확인·등록 또는 환불. 확정 트랜잭션이 닫힌 뒤라 게이트웨이 호출이 락을 늘리지 않는다.
        if (!finishConfirmedPayment(paymentId, userId, target.providerSessionId(), confirmedNow)) {
            throw unappliedPaymentException();
        }
    }

    /**
     * 클라이언트 확정 1단계 — 소유자를 확인하고 재검증에 필요한 값을 뽑는다.
     * - 여기서 보는 상태는 빠른 경로일 뿐이다. 실제 중복 판정은 3단계가 락을 잡고 다시 한다.
     * @return 확정 대상, 이미 확정돼 할 일이 없으면 null
     */
    @Transactional(readOnly = true)
    public CompletionTarget prepareCompletion(Long userId, Long paymentId) {
        Payment payment = paymentRepository
                .findById(paymentId) // 결제 단건 조회(락 없는 빠른 경로)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "결제가 존재하지 않습니다.")); // 404
        if (!payment.getUser().getId().equals(userId)) { // 소유자 검증
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "본인 결제만 확정할 수 있습니다."); // 403
        }
        // 차액과 재청구는 구독에 반영하는 규칙이 체크아웃과 달라 각자의 전용 경로에서만 확정한다.
        if (isProration(payment) || RebillMerchantUid.isRebill(payment.getProviderSessionId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "일반 결제 확정으로 처리할 수 없는 결제입니다."); // 400
        }
        if (isUnapplied(paymentId)) { // 환불이 끝나기 전에는 결제 상태가 SUCCEEDED 라, 상태보다 먼저 본다
            throw unappliedPaymentException();
        }
        if (payment.getStatus() == PaymentStatus.SUCCEEDED) { // 이미 확정됨(멱등)
            return null;
        }
        return new CompletionTarget(
                payment.getProviderSessionId(), // merchant_uid(재검증 대조용)
                payment.getPrice() != null ? payment.getPrice().getAmount() : 0L); // 기대 금액(서버 확정, 테스트 1원)
    }

    /**
     * 확정 단계 — 결제 행을 잠그고 상태를 다시 확인한 뒤 지급한다.
     * - 클라 확정과 대사 배치가 공유하는 마지막 단계다(웹훅은 applyWebhookEvent 가 이미 락을 잡고 들어온다).
     * - 이 트랜잭션 안에는 외부 호출이 없다. PG 재검증은 호출자가 트랜잭션 밖에서 끝내고 들어온다(9절).
     * @return 이 호출이 확정했으면 true
     */
    @Transactional
    public boolean confirmSucceeded(Long paymentId, String providerPaymentId, String receiptUrl, LocalDateTime paidAt) {
        userRepository.limitLockWait("5s");
        Payment payment = paymentRepository
                .findByIdForUpdate(paymentId) // 락을 잡고 최신 상태로 다시 읽는다
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제가 존재하지 않습니다.")); // 400
        return markSucceededAndProvision(payment, providerPaymentId, receiptUrl, paidAt); // 공통 확정 로직으로 수렴
    }

    /**
     * 클라이언트 확정 대상 — 트랜잭션 밖에서 PG 재검증을 하기 위해 결제에서 뽑아둔 값들.
     * - 트랜잭션이 닫힌 뒤에 쓰이므로 엔티티를 그대로 들고 나가지 않는다(지연 로딩 필드 접근 방지).
     */
    public record CompletionTarget(String providerSessionId, long expectedAmount) {}

    /**
     * 대사(reconciliation) — 오래된 미확정(PENDING) 결제를 아임포트 실제 상태로 정리
     * - 이중 확인(클라 확정/웹훅)이 모두 실패한 희귀 케이스까지 복구하는 최후 방어선.
     * - PENDING은 imp_uid가 없으므로 merchant_uid로 역조회한다.
     * - paid면 확정/지급(공통 로직 수렴), failed/cancelled면 상태 전이, 아직 미결이면 건너뜀.
     * - 결제사에 기록이 없는 재청구는 결제창 이탈이 아니라 요청이 닿지 않은 것이므로, 기록을 지워 다시 청구하게 한다.
     * @return 정리 결과(ReconcileOutcome)
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 아임포트 역조회가 트랜잭션 안에 들어가지 않게 한다
    public ReconcileOutcome reconcilePending(Long paymentId) {
        ReconcileTarget target = self.prepareReconcile(paymentId); // 1단계: 대사 대상 여부 판정
        if (target == null) {
            return ReconcileOutcome.UNSETTLED; // 대상 아님(이미 확정/취소됨, 차액 결제)
        }
        PaymentGateway.ReconcileResult r =
                paymentGateway.findPaymentBySessionId(target.merchantUid()); // 2단계: 트랜잭션 밖에서 세션 식별자 역조회
        if (r.lookupFailed) {
            log.warn("대사 판정 불가(결제사 조회 실패) - paymentId: {}", paymentId);
            return ReconcileOutcome.INCONCLUSIVE; // 기록이 없는 게 아니라 모른다. 정상 미결로 두면 경보에서 빠진다
        }
        if (!r.found && RebillMerchantUid.isRebill(target.merchantUid())) {
            return recurringBillingService.discardUnsentCharge(paymentId, LocalDateTime.now());
        }
        if (!r.found || r.status == null) {
            return ReconcileOutcome.UNSETTLED; // 결제 시도 기록 없음(prepare만) → 유지
        }
        ReconcileOutcome outcome = self.applyReconcileResult(paymentId, r, LocalDateTime.now()); // 3단계: 락 + 상태 재확인 + 반영
        // 4단계: 대사로 확정된 결제도 저장 결제수단이나 환불이 필요하다(클라 확정과 웹훅이 모두 실패한 경우).
        if (outcome == ReconcileOutcome.SETTLED && r.status == PaymentGateway.ReconcileStatus.PAID) {
            finishConfirmedPayment(
                    paymentId, target.userId(), target.merchantUid(), true); // 승인을 SETTLED 로 정리한 것은 이 호출이다
        }
        return outcome;
    }

    /**
     * 대사 1단계 — 대사 대상인지 판정하고 역조회 키만 뽑는다.
     * - 여기서 본 PENDING 은 빠른 경로일 뿐이다. 실제 판정은 3단계가 락을 잡고 다시 한다.
     * @return 역조회에 필요한 값, 대상이 아니면 null
     */
    @Transactional(readOnly = true)
    public ReconcileTarget prepareReconcile(Long paymentId) {
        Payment payment = paymentRepository.findById(paymentId).orElse(null); // 결제 조회(락 없는 빠른 경로)
        if (payment == null || payment.getStatus() != PaymentStatus.PENDING) {
            return null; // 대상 아님(이미 확정/취소됨)
        }
        // 차액(proration) 결제는 ProrationPaymentService.reconcilePending 이 플랜 변경까지 처리한다.
        // 여기서 확정하면 markSucceededAndProvision이 '새 구독'을 만들어 오처리되므로 건너뛴다.
        if (payment.getProviderSessionId() != null
                && payment.getProviderSessionId().startsWith("proration_")) {
            return null;
        }
        return new ReconcileTarget(
                payment.getProviderSessionId(), payment.getUser().getId());
    }

    /**
     * 대사 대상 — 트랜잭션 밖에서 역조회와 빌링키 확인을 하기 위해 결제에서 뽑아둔 값들.
     * - 트랜잭션이 닫힌 뒤에 쓰이므로 엔티티를 그대로 들고 나가지 않는다(지연 로딩 필드 접근 방지).
     */
    public record ReconcileTarget(String merchantUid, Long userId) {}

    /**
     * 대사 기간(24시간)을 넘긴 PENDING 결제 정리
     *
     * 왜 필요한가
     * - 결제창을 열고 이탈한 결제는 결제사에 기록이 없어 대사가 정리하지 못하고 PENDING 으로 영원히 남았다
     *   (2026-09-17 운영 53건). 그 상태로는 "기간을 넘긴 pending" 에 경보를 걸면 늘 켜져 있게 된다(ARCHITECTURE 5절).
     * - 그래서 기간을 넘긴 건은 결론을 낸다. 결제사에 기록이 없거나 결제창이 ready 면 CANCELED(세션 만료)로 닫고,
     *   기록이 있으면 기존 대사 규칙으로 정리한다. 결론을 못 내면 INCONCLUSIVE 로 남아 매 주기 경보용 카운터에 잡힌다.
     * - ready 를 닫아도 되는 이유: 결제창은 카드(pay_method card)만 써서 입금을 기다리는 가상계좌가 없다.
     *   닫힌 뒤 성공이 늦게 확정되더라도 markSucceededAndProvision 은 CANCELED 를 막지 않으므로 결제한 사용자는 지급받는다.
     * - 재청구의 ready 는 닫지 않는다. 결제창 없이 서버가 요청한 결제라 이탈이 아니고, 닫으면 다음 시도가 새
     *   merchant_uid 로 나가 이중 청구가 될 수 있다. 결제사에 기록이 없는 재청구는 reconcilePending 과 같이 지운다.
     * - 기간을 넘긴 차액 결제는 결제사가 승인했으면 사람이 본다. 그사이 구독이 갱신됐을 수 있어, 지금 플랜을 올리면
     *   낸 차액과 맞지 않는 기간에 적용된다.
     *
     * @return 정리 결과(ReconcileOutcome)
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 아임포트 역조회가 트랜잭션 안에 들어가지 않게 한다
    public ReconcileOutcome reconcileExpiredPending(Long paymentId) {
        ExpiredTarget target = self.prepareExpiredReconcile(paymentId);
        if (target == null) {
            return ReconcileOutcome.UNSETTLED; // 그사이 다른 경로가 정리함
        }
        PaymentGateway.ReconcileResult r = paymentGateway.findPaymentBySessionId(target.merchantUid());
        if (r.lookupFailed) {
            log.warn("대사 판정 불가(기간 초과, 결제사 조회 실패) - paymentId: {}", paymentId);
            return ReconcileOutcome.INCONCLUSIVE; // 모르는 것을 이탈로 단정해 닫지 않는다
        }
        if (r.status == PaymentGateway.ReconcileStatus.READY && RebillMerchantUid.isRebill(target.merchantUid())) {
            log.warn("대사 판정 불가(기간 초과 재청구가 결제사에서 ready) - paymentId: {}", paymentId);
            return ReconcileOutcome.INCONCLUSIVE;
        }
        if (!r.found && RebillMerchantUid.isRebill(target.merchantUid())) {
            return recurringBillingService.discardUnsentCharge(paymentId, LocalDateTime.now());
        }
        if (!r.found || r.status == PaymentGateway.ReconcileStatus.READY) {
            return self.expireUnpaidPending(paymentId, LocalDateTime.now());
        }
        if (target.proration() && r.status == PaymentGateway.ReconcileStatus.PAID) {
            log.warn("대사 판정 불가(기간 초과 차액 결제가 결제사에서 승인됨) - paymentId: {}", paymentId);
            return ReconcileOutcome.INCONCLUSIVE;
        }
        ReconcileOutcome outcome = self.applyReconcileResult(paymentId, r, LocalDateTime.now());
        if (outcome == ReconcileOutcome.SETTLED && r.status == PaymentGateway.ReconcileStatus.PAID) {
            finishConfirmedPayment(
                    paymentId, target.userId(), target.merchantUid(), true); // reconcilePending 4단계와 같은 이유
        }
        return outcome;
    }

    /**
     * 기간 초과 대사 1단계 — 차액 결제도 포함해 역조회 키를 뽑는다.
     * @return 역조회에 필요한 값, PENDING 이 아니면 null
     */
    @Transactional(readOnly = true)
    public ExpiredTarget prepareExpiredReconcile(Long paymentId) {
        Payment payment = paymentRepository.findById(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.PENDING) {
            return null;
        }
        String sessionId = payment.getProviderSessionId();
        return new ExpiredTarget(
                sessionId, payment.getUser().getId(), sessionId != null && sessionId.startsWith("proration_"));
    }

    /** 기간 초과 대사 대상 — ReconcileTarget 에 차액 결제 여부를 더한 것. */
    public record ExpiredTarget(String merchantUid, Long userId, boolean proration) {}

    /**
     * 기간 초과 대사 2단계 — 락을 잡고 PENDING 을 다시 확인한 뒤 닫는다.
     * @return 닫았으면 SETTLED, 결제사에 묻는 동안 다른 경로가 먼저 정리했으면 UNSETTLED
     */
    @Transactional
    public ReconcileOutcome expireUnpaidPending(Long paymentId, LocalDateTime now) {
        userRepository.limitLockWait("5s");
        Payment payment = paymentRepository.findByIdForUpdate(paymentId).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.PENDING) {
            return ReconcileOutcome.UNSETTLED;
        }
        payment.expireUnpaid(now);
        paymentRepository.save(payment);
        log.info("대사 기간 초과 - 결제되지 않은 결제를 CANCELED 로 닫음 - paymentId: {}", paymentId);
        return ReconcileOutcome.SETTLED;
    }

    /**
     * 대사 3단계 — 결제 행을 잠그고 상태를 다시 확인한 뒤 아임포트 실제 상태를 반영한다.
     * - 1단계에서 본 PENDING 은 낡았을 수 있다. 아임포트에 물어보는 동안 클라 확정이나 웹훅이
     *   먼저 확정을 끝냈다면 여기서 물러나야 한다. 그러지 않으면 같은 결제로 구독이 하나 더 생긴다.
     */
    @Transactional
    public ReconcileOutcome applyReconcileResult(Long paymentId, PaymentGateway.ReconcileResult r, LocalDateTime now) {
        userRepository.limitLockWait("5s");
        Payment payment = paymentRepository.findByIdForUpdate(paymentId).orElse(null); // 락을 잡고 최신 상태로 다시 읽는다
        if (payment == null || payment.getStatus() != PaymentStatus.PENDING) {
            return ReconcileOutcome.UNSETTLED; // 대사 중에 다른 확정 경로가 먼저 정리함
        }
        // 정기결제 재청구는 전용 확정 경로가 처리한다.
        // 아래 markSucceededAndProvision 은 체크아웃 전제라 subscribe()로 '새 구독'을 만든다.
        // 재청구 대상 구독은 연장돼야 하므로 그대로 태우면 고아 구독이 생기고 원래 구독은 해지된다.
        if (RebillMerchantUid.isRebill(payment.getProviderSessionId())) {
            return recurringBillingService.reconcileRebillPayment(payment, r, now);
        }
        switch (r.status) {
            case PAID:
                long expected = (payment.getPrice() != null ? payment.getPrice().getAmount() : 0L); // 서버 확정 금액(테스트 1원)
                if (r.amount != expected) {
                    log.warn("대사 금액 불일치 - paymentId: {}", paymentId);
                    return ReconcileOutcome.INCONCLUSIVE; // 금액 불일치는 자동 확정하지 않는다(사람이 봐야 하므로 판정 불가로 올린다)
                }
                markSucceededAndProvision(payment, r.providerPaymentId, r.receiptUrl, now); // 공통 확정 로직으로 수렴
                log.info("대사 배치로 결제 확정 - paymentId: {}", paymentId);
                return ReconcileOutcome.SETTLED;
            case FAILED:
                payment.applyGatewayFailure(now);
                paymentRepository.save(payment);
                return ReconcileOutcome.SETTLED;
            case CANCELLED:
                payment.applyGatewayCancellation(now);
                paymentRepository.save(payment);
                return ReconcileOutcome.SETTLED;
            default:
                // READY 는 결제창에 머물러 있는 정상 미결이다. UNKNOWN 은 결제사 답을 읽지 못한 것이라 판정 불가다.
                return r.status == PaymentGateway.ReconcileStatus.READY
                        ? ReconcileOutcome.UNSETTLED
                        : ReconcileOutcome.INCONCLUSIVE;
        }
    }

    // 웹훅 본문의 임의 문자열은 기록하지 않고 주문·거래 번호 형식만 남긴다.
    private static String logPaymentReference(String value) {
        return value != null
                        && value.matches(
                                "order_[0-9]{13}|proration_[0-9a-f]{30}|rebill_[0-9]+_[0-9]{8}_[0-9]+_[0-9]+|imp_[0-9]{1,20}")
                ? value
                : "[redacted]";
    }
}
