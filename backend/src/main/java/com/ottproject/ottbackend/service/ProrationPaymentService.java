package com.ottproject.ottbackend.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.dto.PaymentSucceededEventDto;
import com.ottproject.ottbackend.dto.ProrationPaymentRequestDto;
import com.ottproject.ottbackend.dto.ProrationQuoteResponseDto;
import com.ottproject.ottbackend.entity.IdempotencyKey;
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.OutboxEvent;
import com.ottproject.ottbackend.entity.Payment;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
import com.ottproject.ottbackend.enums.PaymentStatus;
import com.ottproject.ottbackend.exception.DuplicateIdempotentRequestException;
import com.ottproject.ottbackend.repository.IdempotencyKeyRepository;
import com.ottproject.ottbackend.repository.MembershipPlanRepository;
import com.ottproject.ottbackend.repository.MembershipSubscriptionRepository;
import com.ottproject.ottbackend.repository.OutboxEventRepository;
import com.ottproject.ottbackend.repository.PaymentRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * ProrationPaymentService
 *
 * 큰 흐름
 * - 차액 결제 전용 서비스로 일반 결제와 분리된 로직을 처리한다.
 * - 차액 계산, 결제 세션 생성, 결제 완료 처리를 담당한다.
 *
 * 메서드 개요
 * - quoteProration: 결제창을 열기 전에 보여 줄 차액 조회
 * - createProrationCheckout: 차액 결제 세션 생성
 * - completeProrationPayment: 차액 결제 완료 처리
 * - reconcilePending: 확정 요청이 오지 않은 차액 결제를 결제사 상태로 정리(대사)
 * - calculateProrationAmount: 차액 계산
 *
 * 이중 확정 방어 구조
 * - 플랜을 올리는 확정 경로는 둘이다: 클라이언트 확정(completeProrationPayment) / 대사 배치(reconcilePending). 웹훅의
 *   확정은 새 구독을 만드는 일반 결제용이라, 닫힌 뒤에 승인된 차액을 환불할 때만 차액 결제를 다룬다.
 * - 두 경로가 겹칠 수 있어 "PENDING 인가" 판정은 반드시 잠근 상태에서 해야 한다. 락 없이 읽고 분기하면 동시 요청
 *   둘 다 통과해 아웃박스가 2건 적재되고 영수증 메일이 2통 나간다.
 * - PaymentCommandService 의 확정 경로와 같은 3단계 구성이다:
 *   prepare(readOnly) → PG 재검증(트랜잭션 밖) → 락+재확인+확정(짧은 트랜잭션).
 * - 이미 처리된 결제에 클라이언트 확정이 오면(대사가 먼저 끝냄, 응답 유실 뒤 재요청) 다시 확정하지 않고 실제 결과를
 *   돌려준다. 낸 돈이 처리됐는데 화면에 실패로 보이지 않게 한다.
 * - 낸 차액을 구독에 반영할 수 없는 경우(서로 다른 결제로 두 번 냈거나, 결제창이 열린 동안 구독이 끝났거나, 실패·취소로
 *   닫힌 뒤에 승인됨)는 확정이 가려내 그 결제를 전액 환불한다.
 */
@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class ProrationPaymentService {
    private final MembershipPlanRepository planRepository;
    private final MembershipSubscriptionRepository subscriptionRepository;
    private final PaymentRepository paymentRepository;
    private final UserRepository userRepository; // 락 대기 상한 설정용
    private final IdempotencyKeyRepository idempotencyKeyRepository; // 세션 생성 멱등키, 반영하지 못한 차액의 환불 시도 기록
    private final PaymentCommandService paymentCommandService; // 반영하지 못한 차액의 환불 실행
    private final PaymentGateway paymentGateway; // 아임포트 재검증(무단 업그레이드 차단)
    private final OutboxEventRepository outboxEventRepository; // 아웃박스 이벤트 리포지토리(영수증 메일 등 부수효과 발행)
    private final ObjectMapper objectMapper; // 이벤트 페이로드 JSON 직렬화

    // 단계별 트랜잭션을 프록시에 태우기 위한 자기 참조(PaymentCommandService 와 같은 이유).
    // 같은 빈 안에서 그냥 호출하면 프록시를 안 타서 @Transactional 이 무시된다.
    @Autowired
    @Lazy
    private ProrationPaymentService self;

    // 테스트 결제 금액(원). 0이면 실제 차액으로 결제(메인 결제와 동일 규칙 → 재검증 통과)
    @Value("${payments.test-amount:0}")
    private long testAmount;

    private static final String CHECKOUT_PURPOSE = "payment.proration-checkout";

    /**
     * 차액 조회 — 결제창에 뜰 금액을 미리 보여 준다. 아무것도 바꾸지 않는다.
     * - 세션 생성과 같은 계산(priceUpgrade)을 쓴다. 세션 생성이 거절할 상황이면 여기서도 같은 이유로 거절한다.
     */
    @Transactional(readOnly = true)
    public ProrationQuoteResponseDto quoteProration(Long userId, String planCode) {
        return new ProrationQuoteResponseDto(
                priceUpgrade(userId, planCode, LocalDateTime.now()).chargeAmount());
    }

    /**
     * 차액 결제 세션 생성
     * - 멱등키는 필수이고 규칙은 일반 체크아웃(PaymentCommandService.checkout)과 같다: 같은 키·같은 내용이면 첫 응답 재생,
     *   같은 키에 다른 내용이면 422, 남의 키나 다른 용도의 키면 409.
     * - 트랜잭션 밖에 두는 이유도 같다. 동시 경합에서 진 요청은 첫 응답을 새 트랜잭션에서 읽어야 한다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Map<String, Object> createProrationCheckout(Long userId, ProrationPaymentRequestDto request) {
        if (request.getPlanCode() == null || request.getPlanCode().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "플랜 코드가 필요합니다.");
        }
        String key = PaymentCommandService.requireCheckoutKey(request.getIdempotencyKey());
        String fingerprint =
                PaymentCommandService.checkoutFingerprint(request.getPlanCode(), request.getPaymentService());
        try {
            return self.openProrationCheckout(userId, request, key, fingerprint);
        } catch (DuplicateIdempotentRequestException e) { // 동시 경합에서 진 쪽: 첫 요청은 이미 커밋됐다
            return self.replayProrationCheckout(userId, key, fingerprint);
        }
    }

    /** 경합에서 진 요청이 첫 응답을 읽는 자리(새 트랜잭션). */
    @Transactional(readOnly = true)
    public Map<String, Object> replayProrationCheckout(Long userId, String key, String fingerprint) {
        IdempotencyKey existing = idempotencyKeyRepository
                .findByKeyValue(key)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "이미 처리된 요청입니다."));
        return replayResponse(existing, userId, fingerprint);
    }

    private Map<String, Object> replayResponse(IdempotencyKey existing, Long userId, String fingerprint) {
        if (!CHECKOUT_PURPOSE.equals(existing.getPurpose()) || !userId.equals(existing.getUserId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "이미 처리된 요청입니다.");
        }
        if (!fingerprint.equals(existing.getRequestFingerprint())) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "같은 요청 키로 다른 결제를 요청할 수 없습니다.");
        }
        try {
            return objectMapper.readValue(existing.getResponseBody(), new TypeReference<Map<String, Object>>() {});
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("저장된 차액 결제 응답을 읽을 수 없습니다 - key: " + existing.getKeyValue(), e);
        }
    }

    /**
     * 차액 결제 세션 생성 본체(트랜잭션). createProrationCheckout 이 키 형식을 확인한 뒤에만 부른다.
     * - 현재 구독과 대상 플랜 간의 차액을 계산하여 결제 세션을 생성한다.
     */
    @Transactional
    public Map<String, Object> openProrationCheckout(
            Long userId, ProrationPaymentRequestDto request, String key, String fingerprint) {
        String pg = getPgByPaymentService(request.getPaymentService()); // 400
        var existingKey = idempotencyKeyRepository.findByKeyValue(key);
        if (existingKey.isPresent()) { // 빠른 경로: 이미 끝난 키
            return replayResponse(existingKey.get(), userId, fingerprint);
        }
        // 멱등키 선삽입: 유니크 제약이 동시 요청을 판정한다. 아래 검증에서 거절되면 키도 함께 롤백된다.
        IdempotencyKey claimedKey;
        try {
            claimedKey = idempotencyKeyRepository.saveAndFlush(
                    IdempotencyKey.createIdempotencyKey(key, CHECKOUT_PURPOSE, null, LocalDateTime.now()));
        } catch (DataIntegrityViolationException e) {
            throw new DuplicateIdempotentRequestException(CHECKOUT_PURPOSE, key, e);
        }

        UpgradePrice price = priceUpgrade(userId, request.getPlanCode(), LocalDateTime.now());
        MembershipPlan targetPlan = price.targetPlan();
        long chargeAmount = price.chargeAmount();

        // 결제 엔티티 생성
        // merchant_uid는 아임포트 정책상 최대 40자 → "proration_"(10) + 하이픈 제거 UUID 30자 = 40자로 고정한다.
        // (초과 시 아임포트가 40자로 잘라 반환하여 webhook 조회/재검증에서 merchant_uid 불일치가 발생했음)
        String providerSessionId =
                "proration_" + UUID.randomUUID().toString().replace("-", "").substring(0, 30);
        User user = User.reference(userId);
        Payment payment = Payment.createPendingPayment(
                user,
                targetPlan,
                com.ottproject.ottbackend.enums.PaymentProvider.IMPORT,
                providerSessionId,
                new com.ottproject.ottbackend.entity.Money(chargeAmount, "KRW"));
        payment.describeAs("플랜 업그레이드 차액 결제");
        payment.attachMetadata("{\"type\":\"proration\",\"currentPlanCode\":\""
                + price.currentPlan().getCode()
                + "\",\"targetPlanCode\":\""
                + targetPlan.getCode() + "\"}");

        paymentRepository.save(payment);

        // 사전 등록(prepare): 세션 식별자에 청구 금액을 고정(메인 결제와 동일한 검증 경로 확보)
        paymentGateway.prepare(providerSessionId, chargeAmount);

        Map<String, Object> response = new HashMap<>();
        response.put("paymentId", payment.getId());
        response.put("providerSessionId", providerSessionId);
        response.put("amount", chargeAmount);
        response.put("pg", pg);
        response.put("redirectUrl", null); // 차액 결제는 리다이렉트 없음
        try {
            claimedKey.recordResponse(userId, fingerprint, objectMapper.writeValueAsString(response)); // 재생용 첫 응답
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("차액 결제 응답을 저장할 수 없습니다 - paymentId: " + payment.getId(), e);
        }

        log.info("차액 결제 세션 생성 완료 - userId: {}, paymentId: {}, amount: {}", userId, payment.getId(), chargeAmount);

        return response;
    }

    /** 플랜을 올리는 데 낼 금액을 정한다. 금액 조회와 세션 생성이 함께 쓴다. 지금 올릴 수 없으면 이유를 담아 400 을 던진다. */
    private UpgradePrice priceUpgrade(Long userId, String planCode, LocalDateTime now) {
        // 현재 활성 구독 조회
        MembershipSubscription currentSubscription = subscriptionRepository
                .findActiveEffectiveByUser(userId, MembershipSubscriptionStatus.ACTIVE, now)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "유효한 구독이 없습니다."));

        // 대상 플랜 조회
        MembershipPlan targetPlan = planRepository
                .findByCode(planCode)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "플랜이 존재하지 않습니다."));

        // 업그레이드인지 확인
        MembershipPlan currentPlan = currentSubscription.getMembershipPlan();
        if (targetPlan.getPrice().getAmount() <= currentPlan.getPrice().getAmount()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "업그레이드만 차액 결제가 가능합니다.");
        }

        // 차액 계산 (구독 조회에 쓴 기준 시각을 그대로 사용)
        Integer prorationAmount = calculateProrationAmount(currentSubscription, targetPlan, now);
        if (prorationAmount <= 0) {
            LocalDateTime endAt = currentSubscription.getEndAt();
            boolean renewing = endAt != null && endAt.isBefore(now); // 종료 시각이 지났는데 유효하면 갱신 유예 중이다
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    renewing
                            ? "정기결제를 처리하는 중이라 지금은 플랜을 올릴 수 없습니다. 결제가 끝난 뒤 다시 시도해주세요."
                            : "남은 이용 기간이 하루가 되지 않아 결제할 차액이 없습니다.");
        }

        // 실제 청구 금액: 테스트 환경에서는 test-amount(예: 1원), 운영에서는 계산된 차액.
        // 메인 결제와 동일한 금액 규칙을 써야 아임포트 재검증(verifyPaymentStatus)이 통과한다.
        return new UpgradePrice(currentPlan, targetPlan, testAmount > 0 ? testAmount : prorationAmount);
    }

    /**
     * 차액 결제 완료 처리
     * - 결제 성공 시 플랜을 즉시 변경하고 구독을 업데이트한다.
     *
     * 3단계로 쪼갠 이유
     * - 예전에는 이 메서드 전체가 한 트랜잭션이었고, 락 없이 읽은 상태로 "PENDING 인가"를 판정한 뒤
     *   PG 재검증을 부르고 확정했다. 판정과 확정 사이가 PortOne 응답 시간만큼 벌어져 있어서
     *   동시 요청(더블클릭 등) 둘 다 판정을 통과했다. 플랜은 같은 값으로 두 번 바뀌어 결과가 같지만,
     *   아웃박스가 2건 적재돼 영수증 메일이 2통 나갔다.
     * - 락을 먼저 잡으면 PG 응답을 기다리는 내내 payments 행 락을 쥐게 된다(ARCHITECTURE 9절 금지).
     *   그래서 재검증은 트랜잭션 밖에서 끝내고, 확정만 짧은 트랜잭션 안에서 락을 잡고 한다.
     *
     * 이미 처리된 결제
     * - 어느 단계에서 거절됐든 결제가 이미 처리돼 있으면 그 결과를 돌려준다. 재검증 불일치도 포함한다: 재검증 직전에
     *   대사가 환불까지 끝냈으면 결제사는 승인 상태가 아니라고 답한다.
     * - 1·3단계는 예외를 그대로 던진다. 대사가 그 예외로 물러나고, 여기서도 예외로 빠져야 4단계 환불을 또 부르지 않는다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // PG 재검증이 트랜잭션 안에 들어가지 않게 한다
    public Map<String, Object> completeProrationPayment(Long userId, Long paymentId, String impUid) {
        try {
            return verifyAndConfirm(userId, paymentId, impUid);
        } catch (ResponseStatusException e) {
            Map<String, Object> settled = self.findSettledResult(userId, paymentId);
            if (settled == null) {
                throw e;
            }
            return settled;
        }
    }

    private Map<String, Object> verifyAndConfirm(Long userId, Long paymentId, String impUid) {
        ProrationCompletionTarget target = self.prepareProrationCompletion(userId, paymentId); // 1단계: 소유자 검증 + 빠른 가드

        // 아임포트 API로 결제 재검증(클라 호출 자체를 신뢰하지 않음 → 결제 없이 무단 업그레이드 차단)
        if (impUid == null || impUid.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "imp_uid가 필요합니다.");
        }
        // 2단계: 트랜잭션 밖에서 재검증
        boolean valid = paymentGateway.verifyPayment(impUid, target.providerSessionId(), target.expectedAmount());
        if (!valid) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "결제 검증에 실패했습니다. (PG 재검증 불일치)");
        }

        return confirmAndRefundUnapplied(userId, paymentId, impUid);
    }

    /**
     * 이미 처리된 차액 결제의 결과를 다시 만든다. 아무것도 바꾸지 않는다.
     * @return 본인 결제가 아니거나, 아직 처리 전이거나, 돌려줄 결과가 없는 상태(실패·취소·사용자 환불)면 null
     */
    @Transactional(readOnly = true)
    public Map<String, Object> findSettledResult(Long userId, Long paymentId) {
        Payment payment = paymentRepository
                .findById(paymentId)
                .filter(p -> p.getUser().getId().equals(userId))
                .orElse(null);
        if (payment == null) {
            return null;
        }
        boolean unapplied = idempotencyKeyRepository
                .findByKeyValue(PaymentCommandService.refundIdempotencyKey(paymentId))
                .filter(PaymentCommandService::isUnappliedRefund)
                .isPresent();
        if (unapplied) { // 환불이 끝나기 전에는 결제 상태가 SUCCEEDED 라, 상태보다 먼저 본다
            return unappliedResponse(paymentId, "구독에 반영하지 못한 차액이라 전액 환불됩니다.");
        }
        return payment.getStatus() == PaymentStatus.SUCCEEDED ? appliedResponse(payment) : null;
    }

    /** 확정 3·4단계. 결제사가 승인을 확인해 준 뒤에만, 트랜잭션 밖에서 부른다. */
    private Map<String, Object> confirmAndRefundUnapplied(Long userId, Long paymentId, String impUid) {
        Map<String, Object> response = self.confirmProrationPayment(userId, paymentId, impUid); // 3단계: 락 + 상태 재확인 + 확정
        if (Boolean.FALSE.equals(response.get("success"))) {
            // 4단계: 낸 차액을 구독에 반영하지 못했다. 환불 시도는 3단계에서 커밋됐고, 호출은 트랜잭션 밖인 여기서 한다.
            try {
                paymentCommandService.refundUnapplied(paymentId);
            } catch (Exception e) {
                // 실패인지 결과를 모르는 것인지 여기서 가릴 수 없다. 커밋된 시도를 환불 선점 대사가 이어받아 마무리한다.
                log.warn(
                        "차액 환불 미확정 - 대사가 이어받음, paymentId: {}, error: {}",
                        paymentId,
                        e.getClass().getSimpleName());
            }
        }
        return response;
    }

    /**
     * 차액 결제 대사 — 확정 요청이 오지 않은(브라우저 종료, 네트워크 단절) PENDING 결제를 결제사 상태로 정리한다.
     * - 승인된 결제는 클라이언트 확정과 같은 3·4단계로 보낸다: 플랜을 올리거나, 반영할 구독이 없으면 전액 환불한다.
     * - 나머지(실패·취소·미결·금액 불일치)는 구독을 건드리지 않으므로 일반 결제의 대사 규칙을 그대로 쓴다.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED) // 결제사 역조회와 환불이 트랜잭션 안에 들어가지 않게 한다
    public ReconcileOutcome reconcilePending(Long paymentId) {
        ProrationReconcileTarget target = self.prepareReconcile(paymentId);
        if (target == null) {
            return ReconcileOutcome.UNSETTLED; // 그사이 확정됨
        }
        PaymentGateway.ReconcileResult r = paymentGateway.findPaymentBySessionId(target.providerSessionId());
        if (r.lookupFailed) {
            log.warn("차액 결제 대사 판정 불가(결제사 조회 실패) - paymentId: {}", paymentId);
            return ReconcileOutcome.INCONCLUSIVE;
        }
        if (!r.found || r.status == null) {
            return ReconcileOutcome.UNSETTLED; // 결제 시도 기록 없음(결제창 이탈)
        }
        if (r.status != PaymentGateway.ReconcileStatus.PAID || r.amount != target.expectedAmount()) {
            return paymentCommandService.applyReconcileResult(paymentId, r, LocalDateTime.now());
        }
        try {
            confirmAndRefundUnapplied(target.userId(), paymentId, r.providerPaymentId);
        } catch (ResponseStatusException e) {
            if (self.prepareReconcile(paymentId) == null) {
                return ReconcileOutcome.UNSETTLED; // 결제사에 묻는 동안 클라이언트 확정이 먼저 끝났다
            }
            throw e;
        }
        log.info("대사 배치로 차액 결제 확정 - paymentId: {}", paymentId);
        return ReconcileOutcome.SETTLED;
    }

    /** 대사 1단계 — 역조회와 확정에 필요한 값을 뽑는다. PENDING 이 아니면 null. */
    @Transactional(readOnly = true)
    public ProrationReconcileTarget prepareReconcile(Long paymentId) {
        return paymentRepository
                .findById(paymentId)
                .filter(payment -> payment.getStatus() == PaymentStatus.PENDING)
                .map(payment -> new ProrationReconcileTarget(
                        payment.getUser().getId(),
                        payment.getProviderSessionId(),
                        payment.getPrice().getAmount()))
                .orElse(null);
    }

    /**
     * 차액 결제 확정 1단계 — 소유자를 확인하고 재검증에 필요한 값을 뽑는다.
     * - 여기서 보는 상태는 빠른 경로일 뿐이다. 실제 중복 판정은 3단계가 락을 잡고 다시 한다.
     * - 실패·취소로 닫힌 결제도 재검증까지 보낸다. 결제사가 뒤늦게 승인했으면 돌려줘야 한다.
     */
    @Transactional(readOnly = true)
    public ProrationCompletionTarget prepareProrationCompletion(Long userId, Long paymentId) {
        // 결제 조회
        Payment payment = paymentRepository
                .findById(paymentId) // 락 없는 빠른 경로
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "결제를 찾을 수 없습니다."));

        // 사용자 확인
        if (!payment.getUser().getId().equals(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "권한이 없습니다.");
        }

        // 결제 상태 확인
        if (payment.getStatus() != PaymentStatus.PENDING && !PaymentCommandService.isClosedUnpaid(payment)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "이미 처리된 결제입니다.");
        }

        return new ProrationCompletionTarget(
                payment.getProviderSessionId(), // merchant_uid(재검증 대조용)
                payment.getPrice() != null ? payment.getPrice().getAmount() : 0L);
    }

    /**
     * 차액 결제 확정 3단계 — 결제 행을 잠그고 상태를 다시 확인한 뒤 플랜을 변경한다.
     * - 1단계에서 본 PENDING 은 낡았을 수 있다. 재검증하는 동안 같은 결제의 다른 요청이 먼저
     *   확정했다면 여기서 물러나야 한다. 그러지 않으면 영수증 메일이 두 번 나간다.
     * - 경합에서 진 쪽은 순차 재요청과 똑같이 400 예외로 물러난다. 클라이언트에 돌려줄 결과로 바꾸는 것은
     *   completeProrationPayment 가 한다.
     * - 이 트랜잭션 안에는 외부 호출이 없다. PG 재검증은 호출자가 트랜잭션 밖에서 끝내고 들어온다(9절).
     * - 락 순서는 payments → subscriptions 다(정본 순서).
     * - 이미 대상 플랜 이상을 쓰고 있거나(탭 두 개에서 각각 결제) 유효한 구독이 없으면(결제창이 열린 동안 만료·해지)
     *   구독을 바꾸지 않고, 이 결제의 전액 환불 시도만 남긴 뒤 success=false 를 돌려준다. 돈은 결제창에서 이미
     *   빠져나갔으므로 예외로 끝내면 결제가 PENDING 으로 남고 돌려주지 못한다.
     * - 실패·취소로 닫힌 결제도 같은 방법으로 환불한다. 닫힌 지 오래됐을 수 있어, 그사이 바뀐 구독에 맞는 차액인지 알 수 없다.
     */
    @Transactional
    public Map<String, Object> confirmProrationPayment(Long userId, Long paymentId, String impUid) {
        userRepository.limitLockWait("5s"); // 아래 두 행 락의 대기 상한(이 트랜잭션 한정)
        Payment payment = paymentRepository
                .findByIdForUpdate(paymentId) // 락을 잡고 최신 상태로 다시 읽는다
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "결제를 찾을 수 없습니다."));

        boolean closed = PaymentCommandService.isClosedUnpaid(payment);
        if (payment.getStatus() != PaymentStatus.PENDING && !closed) { // 재검증 중에 다른 요청이 먼저 확정함
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "이미 처리된 결제입니다.");
        }

        // 결제 성공 처리 (상태·결제시각·완료시각·외부 결제 ID 를 한 번에 확정)
        payment.applyGatewaySuccess(impUid, null, LocalDateTime.now());
        paymentRepository.save(payment);

        if (closed) {
            log.warn("닫힌 차액 결제가 뒤늦게 승인됨 - 전액 환불 예정, userId: {}, paymentId: {}", userId, paymentId);
            return claimUnappliedRefund(paymentId, LocalDateTime.now(), "이미 종료된 결제라 방금 결제한 차액은 전액 환불됩니다.");
        }

        // 플랜 변경 처리
        String metadata = payment.getMetadata();
        String targetPlanCode = extractTargetPlanCodeFromMetadata(metadata);
        MembershipPlan targetPlan = planRepository
                .findByCode(targetPlanCode)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "대상 플랜을 찾을 수 없습니다."));

        // 현재 구독 조회(행 락) — 잠그지 않으면 확정 중에 커밋된 해지가 아래 저장으로 되돌아간다
        LocalDateTime now = LocalDateTime.now();
        MembershipSubscription currentSubscription = subscriptionRepository
                .findActiveEffectiveByUserForUpdate(userId, MembershipSubscriptionStatus.ACTIVE, now)
                .orElse(null);

        if (currentSubscription == null) {
            log.warn("유효한 구독 없이 차액 납부 - 전액 환불 예정, userId: {}, paymentId: {}", userId, paymentId);
            return claimUnappliedRefund(paymentId, now, "이용 중인 구독이 없어 방금 결제한 차액은 전액 환불됩니다.");
        }
        if (currentSubscription.getMembershipPlan().getPrice().getAmount()
                >= targetPlan.getPrice().getAmount()) {
            log.warn("차액 이중 납부 - 전액 환불 예정, userId: {}, paymentId: {}", userId, paymentId);
            return claimUnappliedRefund(paymentId, now, "이미 이용 중인 플랜이라 방금 결제한 차액은 전액 환불됩니다.");
        }

        // 플랜 즉시 변경(교체와 예약 해제를 함께 — 예약이 남으면 배치가 같은 변경을 또 적용한다)
        currentSubscription.changePlanTo(targetPlan);
        subscriptionRepository.save(currentSubscription);

        // [Kafka/Outbox] 영수증 메일 등 부수효과를 일반 결제와 동일하게 아웃박스 경유로 발행한다.
        // - 일반 결제(PaymentCommandService.markSucceededAndProvision)와 동일한 이벤트/토픽을 적재해
        //   OutboxPublisher → payment.succeeded → PaymentEventConsumer의 영수증 메일 경로로 수렴시킨다.
        // - 결제 확정/플랜 변경과 "같은 트랜잭션"(@Transactional)이므로 적재 실패 시 예외를 전파해 함께 롤백한다.
        try {
            PaymentSucceededEventDto evt = new PaymentSucceededEventDto(
                    UUID.randomUUID().toString(), // 이벤트 고유 식별자(컨슈머 멱등 키)
                    payment.getId(),
                    userId,
                    targetPlan.getCode(), // 업그레이드된 플랜 코드(영수증 한글 표기는 컨슈머에서 코드로 매핑)
                    payment.getPrice() != null ? payment.getPrice().getAmount() : null, // 차액 청구액
                    payment.getPaidAt());
            OutboxEvent outbox = OutboxEvent.create(
                    "Payment", // aggregateType
                    String.valueOf(payment.getId()), // aggregateId
                    "PaymentSucceeded", // eventType
                    "payment.succeeded", // topic
                    evt.getEventId(), // eventId
                    objectMapper.writeValueAsString(evt), // payload(JSON)
                    LocalDateTime.now() // 적재 시각
                    );
            outboxEventRepository.save(outbox);
            log.info("차액 결제 아웃박스 적재 완료 - eventId: {}, paymentId: {}", evt.getEventId(), payment.getId());
        } catch (Exception e) {
            // 아웃박스 적재는 결제 확정/플랜 변경과 원자적이어야 한다(영수증 메일 유실 방지). 실패 시 함께 롤백한다.
            log.error("차액 결제 아웃박스 이벤트 적재 실패 - paymentId: {}", payment.getId(), e);
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "아웃박스 이벤트 적재 실패", e);
        }

        log.info("차액 결제 완료 처리 완료 - userId: {}, paymentId: {}, targetPlan: {}", userId, paymentId, targetPlanCode);

        return appliedResponse(payment);
    }

    /** 플랜에 반영된 결제의 응답. 플랜은 결제 확정과 같은 트랜잭션에서 바뀌므로 결제 시각이 곧 적용 시각이다. */
    private Map<String, Object> appliedResponse(Payment payment) {
        Map<String, Object> response = new HashMap<>();
        response.put("success", true);
        response.put("paymentId", payment.getId());
        response.put(
                "planChangeResult",
                Map.of(
                        "changeType",
                        "UPGRADE",
                        "effectiveDate",
                        payment.getPaidAt().toString(),
                        "prorationAmount",
                        payment.getPrice().getAmount(),
                        "message",
                        "플랜이 즉시 업그레이드되었습니다."));
        return response;
    }

    /** 결제 성공 기록과 환불 시도를 함께 커밋한다. 호출 전에 프로세스가 죽어도 대사가 이 키를 보고 환불한다. */
    private Map<String, Object> claimUnappliedRefund(Long paymentId, LocalDateTime now, String errorMessage) {
        idempotencyKeyRepository.save(PaymentCommandService.unappliedRefundClaim(paymentId, now));
        return unappliedResponse(paymentId, errorMessage);
    }

    /** 구독에 반영하지 못해 환불하는 결제의 응답 */
    private Map<String, Object> unappliedResponse(Long paymentId, String errorMessage) {
        Map<String, Object> response = new HashMap<>();
        response.put("success", false);
        response.put("paymentId", paymentId);
        response.put("errorMessage", errorMessage);
        return response;
    }

    /**
     * 차액 계산
     * - 남은 기간에 대한 차액을 계산한다.
     * - 기준 시각(now)을 파라미터로 받는 순수 함수: 내부에서 LocalDateTime.now() 를 부르면
     *   시간을 고정할 수 없어 결정적 테스트가 불가능하다. 테스트 접근을 위해 package-private.
     */
    Integer calculateProrationAmount(
            MembershipSubscription subscription, MembershipPlan targetPlan, LocalDateTime now) {
        LocalDateTime endAt = subscription.getEndAt();

        // 무기한 구독(endAt=null)은 남은 일수를 정의할 수 없어 차액을 계산하지 않는다.
        // findActiveEffectiveByUser 가 "s.endAt is null or s.endAt >= :now" 로 무기한 구독을 허용하므로
        // 이 값이 실제로 도달한다(가드가 없으면 ChronoUnit.DAYS.between(now, null) 에서 NPE → 500).
        // 만료 케이스와 동일하게 0을 반환하면 호출부(priceUpgrade)가 400 으로 정상 거절한다.
        if (endAt == null) {
            return 0;
        }

        // 남은 일수 계산
        long remainingDays = ChronoUnit.DAYS.between(now, endAt);
        if (remainingDays <= 0) {
            return 0;
        }

        // 현재 플랜과 새 플랜의 일일 가격 차이
        Integer currentDailyPrice =
                (int) (subscription.getMembershipPlan().getPrice().getAmount() / 30);
        Integer newDailyPrice = (int) (targetPlan.getPrice().getAmount() / 30);
        Integer dailyDifference = newDailyPrice - currentDailyPrice;

        // 차액 = 일일 차이 × 남은 일수
        Integer prorationAmount = (int) (dailyDifference * remainingDays);

        return Math.max(0, prorationAmount);
    }

    /**
     * 메타데이터에서 대상 플랜 코드 추출
     */
    private String extractTargetPlanCodeFromMetadata(String metadata) {
        try {
            // 간단한 JSON 파싱 (실제로는 Jackson ObjectMapper 사용 권장)
            String targetPlanCodeKey = "\"targetPlanCode\":\"";
            int startIndex = metadata.indexOf(targetPlanCodeKey);
            if (startIndex == -1) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "메타데이터에서 대상 플랜 코드를 찾을 수 없습니다.");
            }
            startIndex += targetPlanCodeKey.length();
            int endIndex = metadata.indexOf("\"", startIndex);
            if (endIndex == -1) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "메타데이터 형식이 올바르지 않습니다.");
            }
            return metadata.substring(startIndex, endIndex);
        } catch (Exception e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "메타데이터 파싱에 실패했습니다.");
        }
    }

    /**
     * 결제 서비스에 따른 PG 설정. 받는 값은 일반 체크아웃과 같다(kakao, toss, nice, 비우면 kakao).
     */
    private String getPgByPaymentService(String paymentService) {
        if (paymentService == null || paymentService.isBlank()) {
            return "kakaopay.TC0ONETIME";
        }

        switch (paymentService.trim().toLowerCase()) {
            case "kakao":
                return "kakaopay.TC0ONETIME";
            case "toss":
                return "tosspay.TC0ONETIME";
            case "nice":
                return "nice.TC0ONETIME";
            default:
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "지원하지 않는 paymentService 입니다.");
        }
    }

    /** 플랜을 올리는 데 낼 금액(chargeAmount 는 테스트 결제 금액이 적용된 실제 청구액) */
    private record UpgradePrice(MembershipPlan currentPlan, MembershipPlan targetPlan, long chargeAmount) {}

    /**
     * 차액 결제 확정 대상 — 트랜잭션 밖에서 PG 재검증을 하기 위해 결제에서 뽑아둔 값들.
     * - 트랜잭션이 닫힌 뒤에 쓰이므로 엔티티를 그대로 들고 나가지 않는다(지연 로딩 필드 접근 방지).
     */
    public record ProrationCompletionTarget(String providerSessionId, long expectedAmount) {}

    /** 차액 결제 대사 대상. 대사에는 로그인한 사용자가 없어 결제 소유자를 함께 뽑는다. */
    public record ProrationReconcileTarget(Long userId, String providerSessionId, long expectedAmount) {}
}
