package com.ottproject.ottbackend.service;

import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

/**
 * ImportPaymentGateway
 *
 * 큰 흐름
 * - 아임포트 REST API와 연동하여 체크아웃 준비, 저장수단 재결제, 환불, 웹훅 기본검증을 수행한다.
 *
 * 메서드 개요
 * - createCheckoutSession: 결제 준비 등록 후 세션ID/리다이렉트URL 반환
 * - issueRefund: 환불 수행
 * - chargeWithSavedMethod: 저장 결제수단 재청구
 * - verifyWebhookBasicValidation: 웹훅 데이터 기본 유효성 검증
 * - getAccessToken: 토큰 발급
 * - verifyPayment: 아임포트 API로 결제 상태 재검증
 *
 * 인터페이스의 providerSessionId 는 아임포트의 merchant_uid, providerPaymentId 는 imp_uid 다.
 * 이 클래스 안에서는 아임포트 용어를 그대로 쓴다.
 */
@Component // 스프링 컴포넌트 등록
@Slf4j
public class ImportPaymentGateway implements PaymentGateway { // IMPORT 구현 시작
    @Value("${iamport.api.base:https://api.iamport.kr}")
    private String apiBase; // API Base

    @Value("${iamport.rest.api-key:}")
    private String apiKey; // REST API Key (application-*.yml: iamport.rest.api-key)

    @Value("${iamport.rest.api-secret:}")
    private String apiSecret; // REST API Secret (application-*.yml: iamport.rest.api-secret)

    private final RestTemplate rest; // 결제 전용 빈

    /**
     * 액세스 토큰 캐시.
     *
     * 이 빈은 싱글턴이고 톰캣 요청 스레드와 스케줄러 스레드가 함께 부른다. volatile 참조 +
     * 불변 홀더로 두어 읽기는 잠그지 않는다. 두 스레드가 동시에 만료를 보고 각자 발급받는 것은
     * 무해하다 — 발급은 부수효과가 없고 아임포트는 이전 토큰을 무효화하지 않는다. 그래서 잠그지 않는다.
     */
    private volatile CachedAccessToken cachedAccessToken;

    /**
     * 만료 여유.
     *
     * expired_at 을 그대로 믿고 만료 직전까지 쓰면, 유효성 검사를 통과한 직후 나간 본 호출이
     * 응답을 받기 전에 토큰이 죽어 401 이 된다. 결제용 RestTemplate 한 건의 최악 체류 시간이
     * 연결 3초 + 읽기 10초 = 13초이므로(RestTemplateConfig.paymentRestTemplate) 그보다 넉넉한
     * 60초로 잡는다. 아임포트 토큰 수명이 30분이라 60초를 버려도 캐시 적중률은 사실상 그대로다.
     */
    private static final long TOKEN_REFRESH_MARGIN_SECONDS = 60L;

    public ImportPaymentGateway(@Qualifier("paymentRestTemplate") RestTemplate rest) {
        this.rest = rest;
    }

    @Override // 인터페이스 구현
    public CheckoutSession createCheckoutSession(
            User user,
            MembershipPlan plan,
            String successUrl,
            String cancelUrl,
            String paymentService,
            long amount) { // 세션 생성(prepare-only)
        String merchantUid = "order_" + System.currentTimeMillis(); // 고유 주문번호
        // NOTE: prepare-only: 서버는 /payments/prepare로 금액을 고정만 합니다. 실제 결제창 호출은 프론트 JS SDK가 수행합니다.
        // dev 환경에서 payments.test-amount가 설정되면 PaymentCommandService에서 전달된 amount(예: 1원)로 prepare합니다.
        prepare(merchantUid, amount); // 결제 준비 등록

        CheckoutSession session = new CheckoutSession(); // 반환 객체 생성
        session.sessionId = merchantUid; // 세션 ID
        // prepare-only 전환: 백엔드는 결제창 URL을 조립하지 않습니다. 프론트가 JS SDK로 호출합니다.
        session.redirectUrl = null; // 사용하지 않음
        return session; // 반환
    }

    /**
     * 결제 사전 등록(prepare) — 특정 merchant_uid에 청구 금액을 고정한다.
     * - 차액 결제처럼 자체 merchant_uid를 쓰는 흐름에서 재사용(메인 결제와 동일한 검증 경로 확보).
     */
    @Override
    public void prepare(String merchantUid, long amount) {
        String prepareBody = String.format("{\"merchant_uid\":\"%s\",\"amount\":%d}", merchantUid, amount); // 준비 바디
        ResponseEntity<java.util.Map> response = callWithToken(
                token -> { // 금액을 고정하는 상태 변경이라 401 재시도 대상이 아니다
                    HttpHeaders h = bearer(token); // 인증 헤더
                    h.setContentType(MediaType.APPLICATION_JSON); // JSON 바디
                    return rest.exchange(
                            apiBase + "/payments/prepare",
                            HttpMethod.POST,
                            new HttpEntity<>(prepareBody, h),
                            java.util.Map.class); // 결제 준비 등록
                });
        requireAccepted(response, "사전등록");
    }

    @Override // 인터페이스 구현
    public RefundResult issueRefund(String providerPaymentId, long amount) { // 환불 실행
        String body = String.format("{\"imp_uid\":\"%s\",\"amount\":%d}", providerPaymentId, amount); // 환불 바디
        ResponseEntity<java.util.Map> response = callWithToken(
                token -> { // 환불 실행이라 401 재시도 대상이 아니다 - 다시 부르면 두 번 나갈 수 있다
                    HttpHeaders h = bearer(token); // 인증 헤더
                    h.setContentType(MediaType.APPLICATION_JSON); // JSON 바디
                    return rest.exchange(
                            apiBase + "/payments/cancel",
                            HttpMethod.POST,
                            new HttpEntity<>(body, h),
                            java.util.Map.class); // 호출
                });
        requireAccepted(response, "환불");

        RefundResult result = new RefundResult(); // 결과
        result.providerRefundId = providerPaymentId; // 결제 imp_uid 사용
        result.refundedAt = java.time.LocalDateTime.now(); // 간단 처리
        return result; // 반환
    }

    /**
     * 환불 여부 역조회 — GET /payments/{imp_uid}
     *
     * 환불 경로는 imp_uid 를 이미 들고 있으므로 단건 조회가 먼저다. 카카오페이 테스트 채널 결제는 단건 조회가 404 라
     * (verifyPayment 와 같은 이유) 그때만 merchant_uid 로 다시 찾는다.
     *
     * 아임포트는 환불을 status="cancelled" 로 표현한다. 판정할 수 없는 모든 경우가 UNKNOWN 이다.
     */
    @Override
    public RefundStatus findRefundStatus(String providerPaymentId, String merchantUid) {
        if (providerPaymentId == null || providerPaymentId.isBlank()) {
            return RefundStatus.UNKNOWN; // 조회할 식별자가 없다
        }
        try {
            // 순수 조회라 401 이면 토큰을 새로 받아 한 번 다시 부른다
            ResponseEntity<java.util.Map> response = callWithTokenRetryingOnce(token -> {
                try {
                    return rest.exchange(
                            apiBase + "/payments/" + providerPaymentId,
                            HttpMethod.GET,
                            new HttpEntity<>(bearer(token)),
                            java.util.Map.class);
                } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
                    return null; // 여기서 잡아야 토큰 발급의 404 가 섞이지 않는다
                }
            });
            if (response == null) {
                return findRefundStatusByMerchantUid(providerPaymentId, merchantUid);
            }
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                log.warn("환불 역조회 응답 비정상 - imp_uid: {}, status: {}", providerPaymentId, response.getStatusCode());
                return RefundStatus.UNKNOWN;
            }
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> res =
                    (java.util.Map<String, Object>) response.getBody().get("response");
            String status = (res == null ? null : (String) res.get("status"));
            if (status == null || !isValidStatus(status)) {
                log.warn("환불 역조회 상태 판정 불가 - imp_uid: {}, status: {}", providerPaymentId, status);
                return RefundStatus.UNKNOWN;
            }
            return "cancelled".equals(status) ? RefundStatus.REFUNDED : RefundStatus.NOT_REFUNDED;
        } catch (Exception e) {
            // 여기서 NOT_REFUNDED 로 떨어뜨리면 조회 실패가 곧 재환불 허용이 된다. 모르면 모른다고 답한다.
            log.warn("환불 역조회 실패 - imp_uid: {}", providerPaymentId, e);
            return RefundStatus.UNKNOWN;
        }
    }

    /**
     * 단건 조회가 404 인 결제의 환불 여부를 merchant_uid 로 판정한다.
     * - 같은 imp_uid 의 기록이 취소면 환불됨, 승인이면 환불 안 됨이다. 기록 없음, 조회 실패, 다른 imp_uid, 그 밖의 상태는
     *   모두 UNKNOWN 이다.
     */
    private RefundStatus findRefundStatusByMerchantUid(String impUid, String merchantUid) {
        if (merchantUid == null || merchantUid.isBlank()) {
            return RefundStatus.UNKNOWN;
        }
        ReconcileResult r = findPaymentBySessionId(merchantUid);
        if (r.found && impUid.equals(r.providerPaymentId)) {
            if (r.status == ReconcileStatus.CANCELLED) {
                return RefundStatus.REFUNDED;
            }
            if (r.status == ReconcileStatus.PAID) {
                return RefundStatus.NOT_REFUNDED;
            }
        }
        log.warn("환불 역조회 판정 불가 - imp_uid: {}, merchant_uid: {}, status: {}", impUid, merchantUid, r.status);
        return RefundStatus.UNKNOWN;
    }

    @Override
    public ChargeResult chargeWithSavedMethod(
            String providerCustomerId,
            String providerMethodId,
            String merchantUid,
            long amount,
            String currency,
            String description) { // 저장수단 청구
        String token = getAccessToken(); // 토큰(청구 요청 전이므로 여기서 실패하면 승인은 일어나지 않았다)
        HttpHeaders h = bearer(token); // 헤더
        h.setContentType(MediaType.APPLICATION_JSON); // JSON
        String body = String.format(
                "{\"customer_uid\":\"%s\",\"merchant_uid\":\"%s\",\"amount\":%d,\"name\":\"%s\"}",
                providerMethodId, merchantUid, amount, description == null ? "Subscription" : description); // 바디
        ResponseEntity<String> res;
        try {
            res = rest.exchange(
                    apiBase + "/subscribe/payments/again",
                    HttpMethod.POST,
                    new HttpEntity<>(body, h),
                    String.class); // 호출
        } catch (org.springframework.web.client.HttpClientErrorException e) {
            // 408·429: 요청이 처리됐는지 알 수 없는 응답이라 거절로 세지 않는다(아래 무응답과 같다).
            int httpStatus = e.getStatusCode().value();
            if (httpStatus == 408 || httpStatus == 429) {
                throw new ChargeException(
                        FailureType.AMBIGUOUS, "HTTP_" + httpStatus, "재청구 결과 확인 불가 - merchant_uid: " + merchantUid);
            }
            // 그 밖의 4xx: 아임포트가 요청 자체를 거부했다. 승인은 일어나지 않았으므로 확정 실패로 취급해도 된다.
            // 401 이면 캐시된 토큰이 죽은 것이라 버린다. 다만 이 청구를 다시 부르지는 않는다 —
            // 재시도 판단은 결정적 merchant_uid 를 쥔 던닝의 몫이고, 여기서 다시 부르면 승인이 두 번 나갈 수 있다.
            if (e.getStatusCode().value() == 401) {
                invalidateAccessToken();
            }
            throw new ChargeException(
                    FailureType.SOFT_DECLINE, "HTTP_" + e.getStatusCode().value(), e.getMessage());
        } catch (org.springframework.web.client.RestClientException e) {
            // 타임아웃/커넥션 리셋/5xx: 요청은 나갔는데 결과를 모른다. 승인됐을 수도 있다.
            // 확정 실패로 단정하면 호출자가 다음 시도를 예약하고, 그 시도는 새 merchant_uid 라 그대로 또 청구된다.
            throw new ChargeException(
                    FailureType.AMBIGUOUS,
                    "NO_RESPONSE",
                    "재청구 응답 확인 불가 - merchant_uid: " + merchantUid + ", " + e.getMessage());
        }

        String resBody = (res != null ? res.getBody() : null); // 바디 추출
        java.util.Map<String, Object> bodyMap = parseJsonToMap(resBody); // 응답 바디 맵

        // 아임포트는 논리적 실패(빌링키 없음 등)도 HTTP 200 + code != 0 + response: null 로 응답한다.
        // 여기서 걸러내지 않으면 실패한 청구가 imp_uid 없는 SUCCEEDED 결제로 저장되고 던닝이 영원히 돌지 않는다.
        Number code = (Number) bodyMap.get("code"); // 아임포트 논리 응답 코드
        String message = (String) bodyMap.get("message"); // 아임포트 실패 메시지
        if (code == null) {
            // 본문이 비었거나 깨져 결과를 읽지 못했다. 승인됐을 수도 있으므로 무응답과 같게 본다.
            throw new ChargeException(
                    FailureType.AMBIGUOUS, "UNREADABLE_RESPONSE", "재청구 응답 판독 불가 - merchant_uid: " + merchantUid);
        }
        if (code.intValue() != 0) {
            throw new ChargeException(
                    FailureType.SOFT_DECLINE,
                    String.valueOf(code.intValue()),
                    message == null ? "아임포트 재청구 실패" : message);
        }

        String status = (String) nested(bodyMap, "response", "status"); // 결제 상태
        String impUid = (String) nested(bodyMap, "response", "imp_uid"); // 외부 결제 ID
        if ("failed".equals(status)) {
            throw new ChargeException(
                    FailureType.SOFT_DECLINE, "NOT_PAID", message == null ? "아임포트 재청구가 승인되지 않음" : message);
        }
        if (!"paid".equals(status) || impUid == null || impUid.isBlank()) {
            // 요청은 받아들여졌는데 승인도 거절도 아니다. 거절로 단정하면 새 merchant_uid 로 또 청구된다.
            throw new ChargeException(
                    FailureType.AMBIGUOUS,
                    "NOT_SETTLED",
                    "재청구 결과 확인 불가 - merchant_uid: " + merchantUid + ", status: " + status);
        }

        ChargeResult result = new ChargeResult(); // 결과
        result.providerPaymentId = impUid; // 외부 결제 ID
        java.time.Instant paid = java.time.Instant.now(); // 간단 처리
        result.paidAt = java.time.LocalDateTime.ofInstant(paid, java.time.ZoneId.systemDefault()); // 지불 시각
        result.receiptUrl = (String) nested(bodyMap, "response", "receipt_url"); // 영수증 URL
        return result; // 반환
    }

    /**
     * 빌링키 발급 여부 확인 — GET /subscribe/customers/{customer_uid}
     *
     * 없는 customer_uid 를 물으면 아임포트는 404 를 준다. 그래서 4xx 는 "발급 안 됨"이라는 답이고,
     * 그 외 예외(타임아웃/5xx)는 "모름"이다. 둘 다 false 로 좁히는 것이 안전한 방향이다 —
     * 이 값이 true 여야만 결제수단이 등록되므로, 틀려서 false 면 등록이 안 될 뿐이지만
     * 틀려서 true 면 빌링키 없는 수단이 저장돼 자동 청구가 계속 거절당한다(그게 원래 있던 결함이다).
     */
    @Override
    public boolean hasBillingKey(String customerUid) {
        if (customerUid == null || customerUid.isBlank()) {
            return false;
        }
        try {
            // 순수 조회라 401 이면 토큰을 새로 받아 한 번 다시 부른다
            ResponseEntity<String> res = callWithTokenRetryingOnce(token -> rest.exchange(
                    apiBase + "/subscribe/customers/" + customerUid,
                    HttpMethod.GET,
                    new HttpEntity<>(bearer(token)),
                    String.class));
            java.util.Map<String, Object> bodyMap = parseJsonToMap(res != null ? res.getBody() : null);
            Number code = (Number) bodyMap.get("code");
            // 아임포트는 논리적 실패도 200 + code != 0 으로 주므로 code 와 response 를 함께 본다.
            return code != null && code.intValue() == 0 && nested(bodyMap, "response", "customer_uid") != null;
        } catch (org.springframework.web.client.HttpClientErrorException e) {
            log.info("빌링키 미발급 - status: {}", e.getStatusCode());
            return false;
        } catch (Exception e) {
            log.warn("빌링키 조회 실패(발급 안 된 것으로 취급) - error: {}", e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public boolean verifyWebhookBasicValidation(String rawBody, java.util.Map<String, String> headers) { // 기본 검증
        // 웹훅 데이터의 기본 유효성만 검증
        if (rawBody == null || rawBody.isBlank()) {
            return false; // 바디 없음
        }

        // 개발 환경에서는 검증 우회 (실제 운영에서는 제거 필요)
        if (isDevelopmentEnvironment()) {
            return true;
        }

        // 포트원 웹훅 형식 검증
        try {
            java.util.Map<String, Object> webhookData = parseJsonToMap(rawBody);

            // 필수 필드 확인 (포트원 웹훅 형식)
            if (webhookData == null || webhookData.isEmpty()) {
                return false; // JSON 파싱 실패
            }

            // imp_uid, merchant_uid, status 필드 존재 여부 확인
            String impUid = (String) webhookData.get("imp_uid");
            String merchantUid = (String) webhookData.get("merchant_uid");
            String status = (String) webhookData.get("status");

            if (impUid == null
                    || impUid.isBlank()
                    || merchantUid == null
                    || merchantUid.isBlank()
                    || status == null
                    || status.isBlank()) {
                return false; // 필수 필드 누락
            }

            // status 값 유효성 확인 (포트원 웹훅 상태값)
            if (!isValidStatus(status)) {
                return false; // 유효하지 않은 상태값
            }

            return true; // 모든 검증 통과
        } catch (Exception e) {
            return false; // JSON 파싱 실패 시 검증 실패
        }
    }

    /**
     * merchant_uid로 결제 상태 역조회
     * - GET /payments/find/{merchant_uid} 사용. 결제 시도가 없으면 found=false.
     * - 조회 자체가 실패하면(네트워크, 5xx, 재시도 후 401) lookupFailed=true 로 "기록 없음"과 구분한다.
     *   기록 없음은 이 조회의 404 하나뿐이다(https://api.iamport.kr/api/docs "거래건이 존재하지 않는 경우"). 200 인데 결제
     *   정보가 없으면 조회 실패로 본다. 기록 없음으로 읽으면 대사가 승인된 재청구를 CANCELED 로 닫고 다시 청구한다.
     * - 아임포트 원문 status 는 여기서 ReconcileStatus 로 정규화한다(어휘를 아는 유일한 지점).
     */
    @Override
    public ReconcileResult findPaymentBySessionId(String merchantUid) {
        ReconcileResult r = new ReconcileResult();
        try {
            // 순수 조회라 401 이면 토큰을 새로 받아 한 번 다시 부른다
            ResponseEntity<java.util.Map> response = callWithTokenRetryingOnce(token -> {
                try {
                    return rest.exchange(
                            apiBase + "/payments/find/" + merchantUid,
                            HttpMethod.GET,
                            new HttpEntity<>(bearer(token)),
                            java.util.Map.class);
                } catch (org.springframework.web.client.HttpClientErrorException.NotFound e) {
                    return null; // 여기서 잡아야 토큰 발급의 404 가 기록 없음으로 섞이지 않는다
                }
            });
            if (response == null) {
                log.info("merchant_uid로 결제 역조회 - 결제사에 기록 없음(404) - merchant_uid: {}", merchantUid);
                return r; // found=false, lookupFailed=false
            }
            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                r.lookupFailed = true; // 예외 없이 돌아온 비정상 응답 = 판정할 수 없다
                return r;
            }
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> res =
                    (java.util.Map<String, Object>) response.getBody().get("response");
            if (res == null) {
                log.warn(
                        "merchant_uid로 결제 역조회 - 200 응답에 결제 정보 없음 - merchant_uid: {}, code: {}",
                        merchantUid,
                        response.getBody().get("code"));
                r.lookupFailed = true;
                return r;
            }
            r.found = true;
            r.status = toReconcileStatus((String) res.get("status"), merchantUid);
            r.providerPaymentId = (String) res.get("imp_uid");
            Number amt = (Number) res.get("amount");
            r.amount = (amt == null ? 0L : amt.longValue());
            r.receiptUrl = (String) res.get("receipt_url");
            return r;
        } catch (Exception e) {
            log.warn("merchant_uid로 결제 역조회 실패 - merchant_uid: {}", merchantUid, e);
            r.lookupFailed = true;
            return r; // found=false 지만 "기록 없음"이 아니라 "모름"
        }
    }

    /**
     * 아임포트 원문 status → ReconcileStatus 정규화
     *
     * 대소문자 변환이나 trim 을 하지 않는다. 관대하게 받으면 "Paid" 같은 값이 PAID 로 읽혀 결제가 확정된다.
     * 돈이 나가는 방향으로 추측하지 않고, 아는 값만 통과시키고 나머지는 UNKNOWN 으로 남긴다.
     * canceled(l 하나) 는 아임포트가 보내지 않지만, 기존 대사 스위치가 받아주던 철자라 그대로 유지한다.
     */
    private ReconcileStatus toReconcileStatus(String status, String merchantUid) {
        if (status == null) {
            log.warn("역조회 응답에 status 없음 - merchant_uid: {}", merchantUid);
            return ReconcileStatus.UNKNOWN;
        }
        switch (status) {
            case "ready":
                return ReconcileStatus.READY;
            case "paid":
                return ReconcileStatus.PAID;
            case "failed":
                return ReconcileStatus.FAILED;
            case "cancelled":
            case "canceled":
                return ReconcileStatus.CANCELLED;
            default:
                // 여기 걸린 결제는 아무도 확정하지 못해 대사 배치가 계속 다시 집는다. 로그가 유일한 단서다.
                log.warn("역조회 상태값 해석 불가 - merchant_uid: {}, status: {}", merchantUid, status);
                return ReconcileStatus.UNKNOWN;
        }
    }

    /**
     * 포트원 웹훅 상태값 유효성 검증
     */
    private boolean isValidStatus(String status) {
        // 포트원 웹훅에서 사용하는 상태값들
        return "ready".equals(status)
                || // 가상계좌 발급
                "paid".equals(status)
                || // 결제 완료
                "cancelled".equals(status)
                || // 결제 취소
                "failed".equals(status); // 결제 실패
    }

    /**
     * 개발 환경 여부 확인
     */
    private boolean isDevelopmentEnvironment() {
        String profile = System.getProperty("spring.profiles.active");
        if (profile == null) {
            profile = System.getenv("SPRING_PROFILES_ACTIVE");
        }
        return "dev".equals(profile) || "local".equals(profile);
    }

    /**
     * 아임포트 API로 결제 상태 재검증
     * - 웹훅 처리 후 실제 결제 상태를 API로 확인하여 보안 강화
     */
    @Override
    public boolean verifyPayment(String impUid, String merchantUid, long expectedAmount) {
        try {
            // 결제 상태 조회 API 호출 — 순수 조회라 401 이면 토큰을 새로 받아 한 번 다시 부른다
            String url = apiBase + "/payments/" + impUid;
            ResponseEntity<java.util.Map> response = callWithTokenRetryingOnce(
                    token -> rest.exchange(url, HttpMethod.GET, new HttpEntity<>(bearer(token)), java.util.Map.class));

            if (!response.getStatusCode().is2xxSuccessful() || response.getBody() == null) {
                return false; // API 호출 실패
            }

            java.util.Map<String, Object> paymentData = response.getBody();
            java.util.Map<String, Object> responseData = (java.util.Map<String, Object>) paymentData.get("response");

            if (responseData == null) {
                return false; // 응답 데이터 없음
            }

            // 결제 상태 확인
            String status = (String) responseData.get("status");
            if (!"paid".equals(status)) {
                return false; // 결제 완료 상태가 아님
            }

            // 금액 확인
            Number amount = (Number) responseData.get("amount");
            if (amount == null || amount.longValue() != expectedAmount) {
                return false; // 금액 불일치
            }

            // merchant_uid 확인
            String actualMerchantUid = (String) responseData.get("merchant_uid");
            if (!merchantUid.equals(actualMerchantUid)) {
                return false; // 주문번호 불일치
            }

            return true; // 모든 검증 통과
        } catch (Exception e) {
            // 카카오페이 테스트 채널(sandbox) 결제는 GET /payments/{imp_uid} 단건 조회가
            // 404("존재하지 않는 결제정보")를 반환하므로 merchant_uid 역조회로 폴백 검증한다.
            log.info("imp_uid 단건 조회 실패 → merchant_uid 폴백 검증 - imp_uid: {}, merchant_uid: {}", impUid, merchantUid);
            return verifyByMerchantUidFallback(impUid, merchantUid, expectedAmount);
        }
    }

    /**
     * merchant_uid 역조회 기반 폴백 검증
     * - imp_uid 단건 조회가 불가한 결제(카카오페이 sandbox 등)를 실시간으로 검증하기 위해 사용.
     */
    private boolean verifyByMerchantUidFallback(String impUid, String merchantUid, long expectedAmount) {
        if (merchantUid == null || merchantUid.isBlank()) {
            return false; // 역조회 불가
        }
        ReconcileResult r = findPaymentBySessionId(merchantUid);
        if (!r.found || r.status != ReconcileStatus.PAID) {
            return false; // 결제 완료 상태가 아님
        }
        if (r.amount != expectedAmount) {
            return false; // 금액 불일치
        }
        if (impUid != null && !impUid.equals(r.providerPaymentId)) {
            return false; // imp_uid 불일치(위조 방어)
        }
        return true; // 검증 통과
    }

    private static String firstNonEmpty(java.util.Map<String, String> headers, String... keys) { // 첫 유효 헤더값
        for (String k : keys) { // 후보 순회
            String v = headers.get(k); // 값 조회
            if (v != null && !v.isBlank()) return v; // 반환
        }
        return null; // 없음
    }

    /**
     * 액세스 토큰 획득 — 유효한 캐시가 있으면 그것을 쓰고, 없을 때만 발급한다.
     *
     * 이 클래스의 여덟 메서드가 본 호출 앞에 토큰 발급을 순차로 붙여 왔다. 한 작업의 실제 상한은
     * 호출 한 건의 상한에 순차 호출 수를 곱한 값이므로(ARCHITECTURE 12), 준비 호출을 없애면
     * 결제 작업 하나의 상한이 20초에서 10초로 내려간다.
     */
    private String getAccessToken() {
        CachedAccessToken cached = this.cachedAccessToken;
        if (cached != null && cached.usableAt(System.currentTimeMillis())) {
            return cached.value;
        }
        return fetchAndCacheAccessToken();
    }

    private String fetchAndCacheAccessToken() {
        HttpHeaders headers = new HttpHeaders(); // 헤더
        headers.setContentType(MediaType.APPLICATION_JSON); // JSON
        String body = String.format("{\"imp_key\":\"%s\",\"imp_secret\":\"%s\"}", apiKey, apiSecret); // 바디
        ResponseEntity<TokenResponse> res = rest.exchange(
                apiBase + "/users/getToken",
                HttpMethod.POST,
                new HttpEntity<>(body, headers),
                TokenResponse.class); // 호출
        TokenResponse tr = (res != null ? res.getBody() : null); // 응답 바디
        if (res == null || !res.getStatusCode().is2xxSuccessful() || tr == null || tr.response == null) {
            throw new IllegalStateException("Failed to get Iamport access token"); // 실패
        }

        Token token = tr.response;
        // 잔여 수명은 아임포트가 함께 준 서버 시각(now)을 기준으로 잰다. 우리 시계가 밀려 있어도
        // 캐시 기간이 틀어지지 않는다. now 가 없거나 여유 시간보다 짧게 남은 응답은 캐시하지 않고
        // 매번 새로 받는다 — 캐시 이전의 동작이라 손해가 없다.
        long lifetimeSeconds = token.expired_at - token.now;
        if (token.now > 0 && lifetimeSeconds > TOKEN_REFRESH_MARGIN_SECONDS) {
            long usableUntilMillis =
                    System.currentTimeMillis() + (lifetimeSeconds - TOKEN_REFRESH_MARGIN_SECONDS) * 1000L;
            this.cachedAccessToken = new CachedAccessToken(token.access_token, usableUntilMillis);
        }
        return token.access_token;
    }

    private void invalidateAccessToken() {
        this.cachedAccessToken = null;
    }

    /**
     * 토큰을 붙여 호출하고, 401 이면 캐시를 버린 뒤 정확히 한 번만 다시 받아 재시도한다.
     *
     * 부수효과가 없는 조회에만 쓴다. 본 호출을 통째로 다시 부르기 때문에, 청구나 환불에 쓰면
     * 승인이 두 번 나갈 수 있다(ARCHITECTURE 5). 재시도가 정확히 한 번인 이유는 아임포트가
     * 자격증명 자체를 거절할 때 폭주하지 않게 하기 위함이다.
     */
    private <T> T callWithTokenRetryingOnce(java.util.function.Function<String, T> call) {
        // 발급 자체의 실패는 여기서 잡지 않는다. 본 호출이 나가기 전이므로 그대로 올려보낸다.
        String token = getAccessToken();
        try {
            return call.apply(token);
        } catch (org.springframework.web.client.HttpClientErrorException e) {
            if (e.getStatusCode().value() != 401) {
                throw e;
            }
            log.info("아임포트 401 - 캐시된 토큰을 버리고 한 번만 재시도한다");
            invalidateAccessToken();
            return call.apply(getAccessToken());
        }
    }

    /**
     * 토큰을 붙여 호출하고, 401 이면 캐시만 버린 채 이 호출은 그대로 실패시킨다.
     *
     * 사전등록·환불은 본 호출을 다시 부르면 외부에 두 번 반영될 수 있어 재시도 대상이 아니다.
     * 캐시를 버리는 것 자체는 부수효과가 없으므로, 뒤따르는 작업은 새 토큰으로 시작한다.
     * 버리지 않으면 서버가 무효화한 토큰을 만료 시각까지 계속 들고 실패한다.
     */
    private <T> T callWithToken(java.util.function.Function<String, T> call) {
        String token = getAccessToken();
        try {
            return call.apply(token);
        } catch (org.springframework.web.client.HttpClientErrorException e) {
            if (e.getStatusCode().value() == 401) {
                log.warn("아임포트 401 - 상태를 바꾸는 호출이라 재시도하지 않고 캐시된 토큰만 버린다");
                invalidateAccessToken();
            }
            throw e;
        }
    }

    /**
     * 아임포트가 요청을 받아들였는지 본문의 code 로 판정한다. 거절이면 예외를 던진다.
     *
     * 아임포트는 논리적 실패(이미 취소된 거래, 취소 한도 초과 등)도 HTTP 200 + code != 0 으로 응답한다.
     * 상태 코드만 보면 거절된 환불이 REFUNDED 로 확정되고, 금액이 고정되지 않은 채 결제창이 열린다.
     * 메시지는 응답과 로그로 나가므로 결제 식별자를 넣지 않는다.
     */
    private void requireAccepted(ResponseEntity<java.util.Map> response, String action) {
        java.util.Map<?, ?> body = response.getBody();
        Object code = body == null ? null : body.get("code");
        if (!(code instanceof Number number) || number.intValue() != 0) {
            throw new IllegalStateException("아임포트 " + action + " 거절 - code: " + code + ", message: "
                    + (body == null ? null : body.get("message")));
        }
    }

    /**
     * 캐시된 토큰과 그 토큰을 쓸 수 있는 시각(여유 시간을 이미 뺀 값).
     */
    private static final class CachedAccessToken {
        private final String value;
        private final long usableUntilMillis;

        private CachedAccessToken(String value, long usableUntilMillis) {
            this.value = value;
            this.usableUntilMillis = usableUntilMillis;
        }

        private boolean usableAt(long nowMillis) {
            return nowMillis < usableUntilMillis;
        }
    }

    private HttpHeaders bearer(String token) { // 인증 헤더 생성
        HttpHeaders h = new HttpHeaders(); // 헤더
        h.setBearerAuth(token); // Bearer
        return h; // 반환
    }

    private Object nested(java.util.Map<?, ?> map, String... keys) { // 중첩 Map 안전 접근
        Object cur = map; // 현재 커서
        for (String k : keys) { // 키 순회
            if (!(cur instanceof java.util.Map)) return null; // 맵 아님
            cur = ((java.util.Map<?, ?>) cur).get(k); // 접근
            if (cur == null) return null; // 없음
        }
        return cur; // 값 반환
    }

    private java.util.Map<String, Object> parseJsonToMap(String json) { // JSON 문자열 → Map 변환
        try {
            if (json == null || json.isBlank()) return java.util.Collections.emptyMap(); // 빈 맵
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper(); // 매퍼 생성
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> m = om.readValue(json, java.util.Map.class); // 파싱
            return m == null ? java.util.Collections.emptyMap() : m; // 널 가드
        } catch (Exception e) {
            return java.util.Collections.emptyMap(); // 실패 시 빈 맵
        }
    }

    @SuppressWarnings("unused")
    private static class TokenResponse { // /users/getToken 응답 매핑
        public int code; // 상태코드
        public String message; // 메시지
        public Token response; // 실제 응답
    }

    @SuppressWarnings("unused")
    private static class Token { // 토큰 바디
        public String access_token; // 액세스 토큰
        public long now; // 서버 시간
        public long expired_at; // 만료 시각(epoch)
    }
}
