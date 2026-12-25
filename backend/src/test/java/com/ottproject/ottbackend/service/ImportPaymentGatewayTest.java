package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.endsWith;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

/**
 * ImportPaymentGateway 웹훅 검증/결제 재검증 테스트
 *
 * 왜 이 테스트가 필요한가
 * - 아임포트 웹훅에는 서명이 없다. 위조 웹훅을 막는 유일한 관문이 verifyPayment 의
 *   "아임포트 API 로 금액/주문번호 재조회 후 대조" 다. 이 대조가 무너지면 결제를 만들지 않고도
 *   구독을 받아낼 수 있다. 그런데 이 클래스에는 테스트가 하나도 없었다.
 * - verifyWebhookBasicValidation 은 dev/local 프로파일에서 검증을 통째로 우회한다.
 *   운영에서 우회가 살아나지 않는다는 것을 고정해 둔다.
 *
 * TokenResponse/Token 은 private 중첩 클래스라 테스트에서 직접 만들 수 없다.
 * 프로덕션 가시성을 테스트 때문에 넓히지 않으려고 리플렉션으로 조립한다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT) // 토큰 발급 스텁이 일부 케이스에서 쓰이지 않는다
class ImportPaymentGatewayTest {

    private static final String API_BASE = "https://api.test";
    private static final String IMP_UID = "imp_123";
    private static final String MERCHANT_UID = "order_123";
    private static final long EXPECTED_AMOUNT = 9900L;
    private static final long IAMPORT_NOW = 1_700_000_000L; // 아임포트가 응답에 실어 주는 서버 시각(epoch)

    private static final String REJECTED = "{\"code\":1,\"message\":\"취소할 수 없는 거래입니다.\",\"response\":null}";
    private static final String WITHOUT_CODE = "{\"message\":null,\"response\":null}";

    @Mock
    private RestTemplate rest;

    private ImportPaymentGateway gateway;

    @BeforeEach
    void setUp() {
        gateway = new ImportPaymentGateway(rest);
        ReflectionTestUtils.setField(gateway, "apiBase", API_BASE);
        ReflectionTestUtils.setField(gateway, "apiKey", "key");
        ReflectionTestUtils.setField(gateway, "apiSecret", "secret");
    }

    /**
     * private 중첩 클래스 ImportPaymentGateway$TokenResponse 를 리플렉션으로 만든다.
     * getAccessToken 이 tr.response.access_token 을 필드로 직접 읽으므로 목으로는 대체할 수 없다.
     */
    private static Object newTokenResponse(String accessToken) throws Exception {
        // 아임포트 토큰 수명은 30분이다. 캐시가 유효하게 살아 있는 평범한 응답.
        return newTokenResponse(accessToken, IAMPORT_NOW, IAMPORT_NOW + 1800L);
    }

    /**
     * now/expired_at 을 직접 지정해 캐시 만료 경계를 만든다.
     * 잔여 수명은 expiredAt - now 로 재므로 두 값을 함께 준다.
     */
    private static Object newTokenResponse(String accessToken, long now, long expiredAt) throws Exception {
        Class<?> tokenResponseType =
                Class.forName("com.ottproject.ottbackend.service.ImportPaymentGateway$TokenResponse");
        Class<?> tokenType = Class.forName("com.ottproject.ottbackend.service.ImportPaymentGateway$Token");

        Constructor<?> tokenCtor = tokenType.getDeclaredConstructor();
        tokenCtor.setAccessible(true);
        Object token = tokenCtor.newInstance();
        Field accessTokenField = tokenType.getDeclaredField("access_token");
        accessTokenField.setAccessible(true);
        accessTokenField.set(token, accessToken);
        Field nowField = tokenType.getDeclaredField("now");
        nowField.setAccessible(true);
        nowField.set(token, now);
        Field expiredAtField = tokenType.getDeclaredField("expired_at");
        expiredAtField.setAccessible(true);
        expiredAtField.set(token, expiredAt);

        Constructor<?> responseCtor = tokenResponseType.getDeclaredConstructor();
        responseCtor.setAccessible(true);
        Object tokenResponse = responseCtor.newInstance();
        Field responseField = tokenResponseType.getDeclaredField("response");
        responseField.setAccessible(true);
        responseField.set(tokenResponse, token);

        return tokenResponse;
    }

    /**
     * 아임포트 API 응답을 URL 로 분기해 흉내낸다.
     * - /users/getToken: 토큰 발급
     * - 그 외: paymentBody 를 그대로 반환(null 이면 예외를 던져 조회 실패를 표현)
     */
    private void givenIamportResponds(Map<String, Object> paymentResponse) throws Exception {
        givenIamportResponds(newTokenResponse("test-token"), paymentResponse);
    }

    /**
     * 토큰 응답까지 지정한다. 캐시 만료 경계를 만드는 테스트가 쓴다.
     */
    private void givenIamportResponds(Object tokenResponse, Map<String, Object> paymentResponse) {
        given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                .willAnswer(invocation -> {
                    String url = invocation.getArgument(0);
                    if (url.endsWith("/users/getToken")) {
                        return ResponseEntity.ok(tokenResponse);
                    }
                    return ResponseEntity.ok(Map.of("response", paymentResponse));
                });
    }

    private void verifyTokenIssuedTimes(int expected) {
        verify(rest, times(expected))
                .exchange(endsWith("/users/getToken"), any(HttpMethod.class), any(HttpEntity.class), any(Class.class));
    }

    private Map<String, Object> paidPayment(long amount, String merchantUid) {
        return Map.of("status", "paid", "amount", amount, "merchant_uid", merchantUid, "imp_uid", IMP_UID);
    }

    @Nested
    @DisplayName("verifyPayment - 위조 웹훅을 막는 유일한 관문")
    class VerifyPaymentStatus {

        @Test
        @DisplayName("결제 완료이고 금액과 주문번호가 모두 일치하면 통과시킨다")
        void acceptsMatchingPaidPayment() throws Exception {
            givenIamportResponds(paidPayment(EXPECTED_AMOUNT, MERCHANT_UID));

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isTrue();
        }

        @Test
        @DisplayName("실제 결제 금액이 기대 금액보다 적으면 거부한다 - 1원 결제로 구독을 받아낼 수 없어야 한다")
        void rejectsUnderpaidAmount() throws Exception {
            givenIamportResponds(paidPayment(1L, MERCHANT_UID));

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isFalse();
        }

        @Test
        @DisplayName("금액이 더 많아도 기대 금액과 다르면 거부한다 - 정확히 일치해야 한다")
        void rejectsAmountMismatchEvenIfHigher() throws Exception {
            givenIamportResponds(paidPayment(EXPECTED_AMOUNT + 1, MERCHANT_UID));

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isFalse();
        }

        @Test
        @DisplayName("아직 결제되지 않은 건은 거부한다")
        void rejectsUnpaidStatus() throws Exception {
            givenIamportResponds(Map.of("status", "ready", "amount", EXPECTED_AMOUNT, "merchant_uid", MERCHANT_UID));

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isFalse();
        }

        @Test
        @DisplayName("다른 주문의 결제를 가져다 붙이면 거부한다 - 주문번호 대조")
        void rejectsMerchantUidMismatch() throws Exception {
            givenIamportResponds(paidPayment(EXPECTED_AMOUNT, "order_someone_else"));

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isFalse();
        }

        @Test
        @DisplayName("아임포트에 결제 기록이 없으면 거부한다")
        void rejectsMissingPaymentRecord() throws Exception {
            Object tokenResponse = newTokenResponse("test-token");
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(tokenResponse);
                        }
                        return ResponseEntity.ok(Map.of()); // response 키 없음
                    });

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("verifyPayment - merchant_uid 폴백(카카오페이 sandbox)")
    class MerchantUidFallback {

        /**
         * imp_uid 단건 조회는 실패시키고, merchant_uid 역조회만 응답하게 한다.
         */
        private void givenSingleLookupFailsAndFindReturns(Map<String, Object> findResponse) throws Exception {
            Object tokenResponse = newTokenResponse("test-token");
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(tokenResponse);
                        }
                        if (url.contains("/payments/find/")) {
                            return ResponseEntity.ok(Map.of("response", findResponse));
                        }
                        throw new RestClientException("404 존재하지 않는 결제정보");
                    });
        }

        @Test
        @DisplayName("단건 조회가 실패해도 역조회로 금액이 맞으면 통과시킨다")
        void fallsBackToMerchantUidLookup() throws Exception {
            givenSingleLookupFailsAndFindReturns(paidPayment(EXPECTED_AMOUNT, MERCHANT_UID));

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isTrue();
        }

        @Test
        @DisplayName("폴백 경로에서도 금액이 다르면 거부한다 - 우회로가 되면 안 된다")
        void fallbackStillChecksAmount() throws Exception {
            givenSingleLookupFailsAndFindReturns(paidPayment(1L, MERCHANT_UID));

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isFalse();
        }

        @Test
        @DisplayName("폴백 경로에서 imp_uid 가 다르면 거부한다 - 남의 결제를 가져다 붙이는 위조 방어")
        void fallbackRejectsImpUidMismatch() throws Exception {
            givenSingleLookupFailsAndFindReturns(Map.of(
                    "status",
                    "paid",
                    "amount",
                    EXPECTED_AMOUNT,
                    "merchant_uid",
                    MERCHANT_UID,
                    "imp_uid",
                    "imp_someone_else"));

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isFalse();
        }

        @Test
        @DisplayName("폴백 경로에서도 결제 완료가 아니면 거부한다")
        void fallbackRejectsUnpaidStatus() throws Exception {
            givenSingleLookupFailsAndFindReturns(Map.of(
                    "status", "failed", "amount", EXPECTED_AMOUNT, "merchant_uid", MERCHANT_UID, "imp_uid", IMP_UID));

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isFalse();
        }
    }

    @Nested
    @DisplayName("findRefundStatus - 단건 조회가 404 인 결제는 merchant_uid 로 판정한다")
    class RefundStatusLookup {

        private static final HttpClientErrorException NOT_FOUND =
                HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null);

        /** 단건 조회와 merchant_uid 조회의 응답을 따로 정한다. 예외를 주면 그 조회가 실패한다. */
        private void givenLookups(Object single, Object byMerchantUid) throws Exception {
            Object tokenResponse = newTokenResponse("test-token");
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(tokenResponse);
                        }
                        Object result = url.endsWith("/payments/find/" + MERCHANT_UID) ? byMerchantUid : single;
                        if (result instanceof RuntimeException failure) {
                            throw failure;
                        }
                        return ResponseEntity.ok(Map.of("response", result));
                    });
        }

        private Map<String, Object> payment(String status, String impUid) {
            return Map.of("status", status, "amount", EXPECTED_AMOUNT, "merchant_uid", MERCHANT_UID, "imp_uid", impUid);
        }

        private PaymentGateway.RefundStatus lookup() {
            return gateway.findRefundStatus(IMP_UID, MERCHANT_UID);
        }

        @ParameterizedTest
        @CsvSource({
            "cancelled, REFUNDED",
            "paid, NOT_REFUNDED",
            "ready, UNKNOWN",
            "failed, UNKNOWN",
            "CANCELLED, UNKNOWN"
        })
        @DisplayName("같은 결제의 기록이 취소면 환불됨, 승인이면 환불 안 됨이고 나머지는 모른다")
        void fallsBackToMerchantUid(String status, PaymentGateway.RefundStatus expected) throws Exception {
            givenLookups(NOT_FOUND, payment(status, IMP_UID));

            assertThat(lookup()).isEqualTo(expected);
        }

        @ParameterizedTest
        @ValueSource(strings = {"cancelled", "paid"})
        @DisplayName("주문번호로 찾은 기록이 다른 결제면 모른다")
        void otherPaymentIsUnknown(String status) throws Exception {
            givenLookups(NOT_FOUND, payment(status, "imp_someone_else"));

            assertThat(lookup()).isEqualTo(PaymentGateway.RefundStatus.UNKNOWN);
        }

        @Test
        @DisplayName("주문번호로도 기록이 없으면 모른다")
        void noRecordIsUnknown() throws Exception {
            givenLookups(NOT_FOUND, NOT_FOUND);

            assertThat(lookup()).isEqualTo(PaymentGateway.RefundStatus.UNKNOWN);
        }

        @Test
        @DisplayName("주문번호 조회가 실패하면 모른다")
        void failedFallbackIsUnknown() throws Exception {
            givenLookups(NOT_FOUND, new RestClientException("read timed out"));

            assertThat(lookup()).isEqualTo(PaymentGateway.RefundStatus.UNKNOWN);
        }

        @Test
        @DisplayName("단건 조회가 404 가 아닌 이유로 실패하면 주문번호로 넘어가지 않고 모른다")
        void onlyNotFoundFallsBack() throws Exception {
            givenLookups(new RestClientException("read timed out"), payment("paid", IMP_UID));

            assertThat(lookup()).isEqualTo(PaymentGateway.RefundStatus.UNKNOWN);
        }

        @Test
        @DisplayName("토큰 발급의 404 는 결제를 조회하지 못한 것이라 주문번호 조회로 넘어가지 않고 모른다")
        void tokenNotFoundIsUnknown() {
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willThrow(NOT_FOUND);

            assertThat(lookup()).isEqualTo(PaymentGateway.RefundStatus.UNKNOWN);
            verify(rest, never())
                    .exchange(contains("/payments/"), any(HttpMethod.class), any(HttpEntity.class), any(Class.class));
        }

        @Test
        @DisplayName("단건 조회가 되면 그 상태로 판정한다")
        void singleLookupComesFirst() throws Exception {
            givenLookups(payment("cancelled", IMP_UID), payment("paid", IMP_UID));

            assertThat(lookup()).isEqualTo(PaymentGateway.RefundStatus.REFUNDED);
        }
    }

    @Nested
    @DisplayName("findPaymentBySessionId - 원문 상태값 정규화")
    class ReconcileStatusNormalization {

        /**
         * 대사 배치가 상태를 잘못 읽으면 결과가 둘 중 하나다: 승인 안 된 결제를 확정해 무료 구독을 주거나,
         * 승인된 결제를 영원히 미결로 남겨 대사가 같은 건을 계속 다시 집는다. 그래서 어휘 해석을 고정한다.
         */
        @Test
        @DisplayName("paid 는 PAID 로 읽고 imp_uid/금액/영수증을 함께 싣는다")
        void mapsPaid() throws Exception {
            givenIamportResponds(Map.of(
                    "status",
                    "paid",
                    "amount",
                    EXPECTED_AMOUNT,
                    "imp_uid",
                    IMP_UID,
                    "receipt_url",
                    "https://receipt.test/1"));

            PaymentGateway.ReconcileResult r = gateway.findPaymentBySessionId(MERCHANT_UID);

            assertThat(r.found).isTrue();
            assertThat(r.status).isEqualTo(PaymentGateway.ReconcileStatus.PAID);
            assertThat(r.providerPaymentId).isEqualTo(IMP_UID);
            assertThat(r.amount).isEqualTo(EXPECTED_AMOUNT);
            assertThat(r.receiptUrl).isEqualTo("https://receipt.test/1");
        }

        @Test
        @DisplayName("cancelled 는 CANCELLED 로 읽는다")
        void mapsCancelled() throws Exception {
            givenIamportResponds(Map.of("status", "cancelled", "amount", EXPECTED_AMOUNT, "imp_uid", IMP_UID));

            assertThat(gateway.findPaymentBySessionId(MERCHANT_UID).status)
                    .isEqualTo(PaymentGateway.ReconcileStatus.CANCELLED);
        }

        @Test
        @DisplayName("모르는 상태값은 UNKNOWN 이다 - 결제사가 어휘를 바꿔도 임의로 해석하지 않는다")
        void mapsUnrecognizedStatusToUnknown() throws Exception {
            givenIamportResponds(Map.of("status", "settled", "amount", EXPECTED_AMOUNT, "imp_uid", IMP_UID));

            PaymentGateway.ReconcileResult r = gateway.findPaymentBySessionId(MERCHANT_UID);

            assertThat(r.found).isTrue(); // 기록은 있다
            assertThat(r.status).isEqualTo(PaymentGateway.ReconcileStatus.UNKNOWN); // 다만 판정할 수 없다
        }

        @Test
        @DisplayName("대소문자가 다르면 PAID 로 읽지 않는다 - 관대하게 받으면 승인 안 된 결제가 확정된다")
        void doesNotGuessOnCasing() throws Exception {
            givenIamportResponds(Map.of("status", "Paid", "amount", EXPECTED_AMOUNT, "imp_uid", IMP_UID));

            assertThat(gateway.findPaymentBySessionId(MERCHANT_UID).status)
                    .isEqualTo(PaymentGateway.ReconcileStatus.UNKNOWN);
        }

        @Test
        @DisplayName("status 가 없으면 UNKNOWN 이다")
        void mapsMissingStatusToUnknown() throws Exception {
            givenIamportResponds(Map.of("amount", EXPECTED_AMOUNT, "imp_uid", IMP_UID));

            assertThat(gateway.findPaymentBySessionId(MERCHANT_UID).status)
                    .isEqualTo(PaymentGateway.ReconcileStatus.UNKNOWN);
        }

        @Test
        @DisplayName("조회가 예외로 끝나면 found=false 다 - 한 건의 실패가 대사 배치를 멈추면 안 된다")
        void swallowsLookupFailure() throws Exception {
            Object tokenResponse = newTokenResponse("test-token");
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(tokenResponse);
                        }
                        throw new RestClientException("connection reset");
                    });

            PaymentGateway.ReconcileResult r = gateway.findPaymentBySessionId(MERCHANT_UID);

            assertThat(r.found).isFalse();
            assertThat(r.lookupFailed).isTrue(); // "기록 없음"이 아니라 "모름"이다 - 대사가 판정 불가로 센다
        }

        @Test
        @DisplayName("404 는 결제사에 기록이 없다는 답이다 - 조회 실패로 세지 않는다(결제창 이탈이 매 주기 경보가 되면 안 된다)")
        void notFoundIsNoRecordNotLookupFailure() throws Exception {
            givenLookupThrows(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

            PaymentGateway.ReconcileResult r = gateway.findPaymentBySessionId(MERCHANT_UID);

            assertThat(r.found).isFalse();
            assertThat(r.lookupFailed).isFalse();
        }

        @Test
        @DisplayName("토큰 발급의 404 는 기록 없음이 아니라 조회 실패다 - 결제를 조회하지도 못했다")
        void tokenNotFoundIsLookupFailure() {
            given(rest.exchange(
                            endsWith("/users/getToken"),
                            any(HttpMethod.class),
                            any(HttpEntity.class),
                            any(Class.class)))
                    .willThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

            PaymentGateway.ReconcileResult r = gateway.findPaymentBySessionId(MERCHANT_UID);

            assertThat(r.found).isFalse();
            assertThat(r.lookupFailed).isTrue();
        }

        @Test
        @DisplayName("5xx 는 조회 실패다")
        void serverErrorIsLookupFailure() throws Exception {
            givenLookupThrows(HttpServerErrorException.create(HttpStatus.BAD_GATEWAY, "Bad Gateway", null, null, null));

            assertThat(gateway.findPaymentBySessionId(MERCHANT_UID).lookupFailed)
                    .isTrue();
        }

        /**
         * 문서가 정한 "거래 없음"은 404 다. 200 인데 결제 정보가 없으면 결제사가 무엇을 답한 것인지 모른다.
         * 이것을 기록 없음으로 읽으면 승인된 재청구가 CANCELED 로 닫히고 새 주문번호로 다시 청구된다.
         */
        @ParameterizedTest
        @ValueSource(strings = {REJECTED, WITHOUT_CODE, "{\"code\":0,\"message\":null,\"response\":null}"})
        @DisplayName("200 인데 결제 정보가 없으면 기록 없음이 아니라 조회 실패다")
        void okWithoutPaymentIsLookupFailure(String body) throws Exception {
            Object tokenResponse = newTokenResponse("test-token");
            Map<?, ?> parsed = new ObjectMapper().readValue(body, Map.class);
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        return ResponseEntity.ok(url.endsWith("/users/getToken") ? tokenResponse : parsed);
                    });

            PaymentGateway.ReconcileResult r = gateway.findPaymentBySessionId(MERCHANT_UID);

            assertThat(r.found).isFalse();
            assertThat(r.lookupFailed).isTrue();
        }

        private void givenLookupThrows(RuntimeException failure) throws Exception {
            Object tokenResponse = newTokenResponse("test-token");
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(tokenResponse);
                        }
                        throw failure;
                    });
        }
    }

    @Nested
    @DisplayName("chargeWithSavedMethod - 아임포트 논리 실패를 성공으로 오인하면 안 된다")
    class ChargeWithSavedMethod {

        /**
         * /subscribe/payments/again 은 String 으로 응답을 받으므로 원문 JSON 을 그대로 돌려준다.
         */
        private void givenAgainResponds(String rawJson) throws Exception {
            Object tokenResponse = newTokenResponse("test-token");
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(tokenResponse);
                        }
                        return ResponseEntity.ok(rawJson);
                    });
        }

        private PaymentGateway.ChargeResult charge() {
            return gateway.chargeWithSavedMethod(
                    "cust_1", "billing_1", "rebill_10_20260808_1_100", EXPECTED_AMOUNT, "KRW", "Subscription renewal");
        }

        /**
         * 아임포트는 빌링키가 없어도 HTTP 200 을 준다. code 만이 실패를 알려준다.
         */
        @Test
        @DisplayName("code 가 0 이 아니면 ChargeException 을 던진다 - HTTP 200 이어도 실패다")
        void throwsWhenCodeIsNotZero() throws Exception {
            givenAgainResponds("{\"code\":-1,\"message\":\"등록된 빌링키가 없습니다.\",\"response\":null}");

            assertThatThrownBy(this::charge)
                    .isInstanceOf(PaymentGateway.ChargeException.class)
                    .hasMessage("등록된 빌링키가 없습니다.")
                    .extracting(e -> ((PaymentGateway.ChargeException) e).errorCode)
                    .isEqualTo("-1");
        }

        @Test
        @DisplayName("code 가 0 이어도 status 가 paid 가 아니면 ChargeException 을 던진다")
        void throwsWhenStatusIsNotPaid() throws Exception {
            givenAgainResponds(
                    "{\"code\":0,\"message\":null," + "\"response\":{\"status\":\"failed\",\"imp_uid\":\"imp_1\"}}");

            assertThatThrownBy(this::charge).isInstanceOf(PaymentGateway.ChargeException.class);
        }

        /**
         * 거절로 처리하면 다음 시도가 새 주문번호로 나가므로, 승인됐을 수 있는 응답은 대사가 확인할 때까지 남겨야 한다.
         */
        @ParameterizedTest
        @ValueSource(
                strings = {
                    "",
                    "<html>502 Bad Gateway</html>",
                    WITHOUT_CODE,
                    "{\"code\":0,\"message\":null,\"response\":null}",
                    "{\"code\":0,\"message\":null,\"response\":{\"status\":\"paid\"}}",
                    "{\"code\":0,\"message\":null,\"response\":{\"status\":\"ready\",\"imp_uid\":\"imp_1\"}}"
                })
        @DisplayName("200 이지만 승인도 거절도 읽어낼 수 없는 응답은 거절이 아니라 결과 불명이다")
        void unreadableResponseIsAmbiguous(String body) throws Exception {
            givenAgainResponds(body);

            assertThatThrownBy(this::charge)
                    .extracting(e -> ((PaymentGateway.ChargeException) e).failureType)
                    .isEqualTo(PaymentGateway.FailureType.AMBIGUOUS);
        }

        @ParameterizedTest
        @ValueSource(ints = {408, 429})
        @DisplayName("408·429 는 처리됐는지 알 수 없으므로 결과 불명이다")
        void timeoutAndThrottleAreAmbiguous(int httpStatus) throws Exception {
            Object tokenResponse = newTokenResponse("test-token");
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(tokenResponse);
                        }
                        throw new HttpClientErrorException(HttpStatus.valueOf(httpStatus));
                    });

            assertThatThrownBy(this::charge)
                    .extracting(e -> ((PaymentGateway.ChargeException) e).failureType)
                    .isEqualTo(PaymentGateway.FailureType.AMBIGUOUS);
        }

        @ParameterizedTest
        @ValueSource(
                strings = {
                    "{\"code\":-1,\"message\":\"한도 초과\",\"response\":null}",
                    "{\"code\":0,\"message\":null,\"response\":{\"status\":\"failed\",\"imp_uid\":\"imp_1\"}}"
                })
        @DisplayName("결제사가 거절을 명시하면 확정 거절이다 - 결과 불명으로 넓히면 다음 결제수단으로 넘어가지 못한다")
        void explicitDeclineStaysDecline(String body) throws Exception {
            givenAgainResponds(body);

            assertThatThrownBy(this::charge)
                    .extracting(e -> ((PaymentGateway.ChargeException) e).failureType)
                    .isEqualTo(PaymentGateway.FailureType.SOFT_DECLINE);
        }

        @Test
        @DisplayName("code 가 0 이고 status 가 paid 여도 imp_uid 가 없으면 ChargeException 을 던진다")
        void throwsWhenImpUidMissing() throws Exception {
            givenAgainResponds("{\"code\":0,\"message\":null,\"response\":{\"status\":\"paid\"}}");

            assertThatThrownBy(this::charge).isInstanceOf(PaymentGateway.ChargeException.class);
        }

        @Test
        @DisplayName("정상 응답이면 ChargeResult 를 반환한다")
        void returnsResultOnSuccess() throws Exception {
            givenAgainResponds("{\"code\":0,\"message\":null,\"response\":{\"status\":\"paid\"," + "\"imp_uid\":\""
                    + IMP_UID + "\",\"receipt_url\":\"https://receipt.test/1\"}}");

            PaymentGateway.ChargeResult result = charge();

            assertThat(result.providerPaymentId).isEqualTo(IMP_UID);
            assertThat(result.receiptUrl).isEqualTo("https://receipt.test/1");
            assertThat(result.paidAt).isNotNull();
        }
    }

    @Nested
    @DisplayName("issueRefund·prepare - 아임포트의 논리적 거절(HTTP 200 + code != 0)을 성공으로 오인하면 안 된다")
    class LogicalRejection {

        /** 실제 RestTemplate 처럼 요청한 응답 타입(Map 또는 String)에 맞춰 같은 본문을 돌려준다. */
        private void givenBody(String rawJson) throws Exception {
            Object tokenResponse = newTokenResponse("test-token");
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(tokenResponse);
                        }
                        Class<?> type = invocation.getArgument(3);
                        return ResponseEntity.ok(
                                type == String.class ? rawJson : new ObjectMapper().readValue(rawJson, type));
                    });
        }

        @ParameterizedTest
        @ValueSource(strings = {REJECTED, WITHOUT_CODE})
        @DisplayName("환불이 거절되거나 code 가 없으면 예외를 던진다 - 돈이 돌아가지 않았는데 REFUNDED 로 확정되면 안 된다")
        void refundThrows(String body) throws Exception {
            givenBody(body);

            assertThatThrownBy(() -> gateway.issueRefund(IMP_UID, EXPECTED_AMOUNT))
                    .isInstanceOf(IllegalStateException.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {REJECTED, WITHOUT_CODE})
        @DisplayName("사전등록이 거절되면 예외를 던진다 - 금액이 고정되지 않은 채 결제창이 열리면 안 된다")
        void prepareThrows(String body) throws Exception {
            givenBody(body);

            assertThatThrownBy(() -> gateway.prepare(MERCHANT_UID, EXPECTED_AMOUNT))
                    .isInstanceOf(IllegalStateException.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {REJECTED, WITHOUT_CODE})
        @DisplayName("체크아웃 세션의 사전등록이 거절돼도 예외를 던진다")
        void createCheckoutSessionThrows(String body) throws Exception {
            givenBody(body);

            assertThatThrownBy(() -> gateway.createCheckoutSession(null, null, null, null, "kakao", EXPECTED_AMOUNT))
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("code 가 0 이면 환불·사전등록이 정상으로 끝난다")
        void acceptsZeroCode() throws Exception {
            givenBody("{\"code\":0,\"message\":null,\"response\":{}}");

            assertThat(gateway.issueRefund(IMP_UID, EXPECTED_AMOUNT).providerRefundId)
                    .isEqualTo(IMP_UID);
            gateway.prepare(MERCHANT_UID, EXPECTED_AMOUNT);
            assertThat(gateway.createCheckoutSession(null, null, null, null, "kakao", EXPECTED_AMOUNT).sessionId)
                    .startsWith("order_");
        }
    }

    @Nested
    @DisplayName("verifyWebhookBasicValidation")
    class WebhookBasicValidation {

        private static final String VALID_BODY =
                "{\"imp_uid\":\"imp_1\",\"merchant_uid\":\"order_1\",\"status\":\"paid\"}";

        @Test
        @DisplayName("필수 필드가 모두 있고 상태값이 유효하면 통과시킨다")
        void acceptsWellFormedWebhook() {
            assertThat(gateway.verifyWebhookBasicValidation(VALID_BODY, Map.of()))
                    .isTrue();
        }

        @Test
        @DisplayName("본문이 없으면 거부한다")
        void rejectsEmptyBody() {
            assertThat(gateway.verifyWebhookBasicValidation(null, Map.of())).isFalse();
            assertThat(gateway.verifyWebhookBasicValidation("   ", Map.of())).isFalse();
        }

        @Test
        @DisplayName("JSON 이 아니면 거부한다 - 파싱 실패가 예외로 새어나가면 안 된다")
        void rejectsMalformedJson() {
            assertThat(gateway.verifyWebhookBasicValidation("not json at all", Map.of()))
                    .isFalse();
        }

        @Test
        @DisplayName("imp_uid 나 merchant_uid 가 빠지면 거부한다")
        void rejectsMissingIdentifiers() {
            assertThat(gateway.verifyWebhookBasicValidation(
                            "{\"merchant_uid\":\"order_1\",\"status\":\"paid\"}", Map.of()))
                    .isFalse();
            assertThat(gateway.verifyWebhookBasicValidation("{\"imp_uid\":\"imp_1\",\"status\":\"paid\"}", Map.of()))
                    .isFalse();
        }

        @Test
        @DisplayName("상태값이 비어 있으면 거부한다")
        void rejectsBlankStatus() {
            assertThat(gateway.verifyWebhookBasicValidation(
                            "{\"imp_uid\":\"imp_1\",\"merchant_uid\":\"order_1\",\"status\":\"  \"}", Map.of()))
                    .isFalse();
        }

        @Test
        @DisplayName("아임포트가 쓰지 않는 상태값은 거부한다")
        void rejectsUnknownStatus() {
            assertThat(gateway.verifyWebhookBasicValidation(
                            "{\"imp_uid\":\"imp_1\",\"merchant_uid\":\"order_1\",\"status\":\"succeeded\"}", Map.of()))
                    .isFalse();
        }

        @Test
        @DisplayName("아임포트가 쓰는 네 가지 상태값을 모두 받는다")
        void acceptsAllIamportStatuses() {
            for (String status : new String[] {"ready", "paid", "cancelled", "failed"}) {
                String body =
                        String.format("{\"imp_uid\":\"imp_1\",\"merchant_uid\":\"order_1\",\"status\":\"%s\"}", status);
                assertThat(gateway.verifyWebhookBasicValidation(body, Map.of()))
                        .as("상태값 %s", status)
                        .isTrue();
            }
        }
    }

    /**
     * 왜 이 테스트가 필요한가
     * - 여덟 메서드가 본 호출 앞에 토큰 발급을 순차로 붙여서, 결제 작업 하나의 실제 상한이
     *   설정값의 두 배였다(ARCHITECTURE 12). 준비 호출이 사라졌다는 것은 컨텍스트가 뜨는 것으로는
     *   증명되지 않는다. /users/getToken 이 몇 번 나갔는지를 직접 센다.
     */
    @Nested
    @DisplayName("액세스 토큰 캐시")
    class AccessTokenCaching {

        @Test
        @DisplayName("연속 호출에서 토큰 발급은 한 번만 나간다 - 작업당 왕복이 2회에서 1회로 준다")
        void issuesTokenOnceAcrossConsecutiveCalls() throws Exception {
            givenIamportResponds(paidPayment(EXPECTED_AMOUNT, MERCHANT_UID));

            gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT);
            gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT);
            gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT);

            verifyTokenIssuedTimes(1);
            verify(rest, times(3))
                    .exchange(contains("/payments/"), any(HttpMethod.class), any(HttpEntity.class), any(Class.class));
        }

        @Test
        @DisplayName("만료된 토큰은 캐시하지 않고 매번 새로 받는다")
        void refetchesWhenTokenHasNoUsableLifetimeLeft() throws Exception {
            // expired_at 이 now 와 같다 = 남은 수명 0. 여유 시간을 빼면 쓸 수 없으므로 캐시에 올리지 않는다.
            givenIamportResponds(
                    newTokenResponse("stale-token", IAMPORT_NOW, IAMPORT_NOW),
                    paidPayment(EXPECTED_AMOUNT, MERCHANT_UID));

            gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT);
            gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT);

            verifyTokenIssuedTimes(2);
        }

        @Test
        @DisplayName("401 이 오면 토큰을 버리고 다시 받아 한 번만 재시도한다")
        void discardsTokenAndRetriesOnceOnUnauthorized() throws Exception {
            AtomicInteger tokenIssues = new AtomicInteger();
            AtomicInteger lookups = new AtomicInteger();
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(newTokenResponse("token-" + tokenIssues.incrementAndGet()));
                        }
                        if (url.contains("/payments/find/")) {
                            // 재시도가 없으면 verifyPayment 가 merchant_uid 폴백으로 새어나간다. 그 경로를 막아 구분한다.
                            throw new RestClientException("폴백으로 샜다면 재시도가 일어나지 않은 것이다");
                        }
                        if (lookups.incrementAndGet() == 1) {
                            throw new HttpClientErrorException(HttpStatus.UNAUTHORIZED);
                        }
                        return ResponseEntity.ok(Map.of("response", paidPayment(EXPECTED_AMOUNT, MERCHANT_UID)));
                    });

            assertThat(gateway.verifyPayment(IMP_UID, MERCHANT_UID, EXPECTED_AMOUNT))
                    .isTrue();
            assertThat(tokenIssues.get()).isEqualTo(2); // 최초 1회 + 401 후 재발급 1회
            assertThat(lookups.get()).isEqualTo(2); // 재시도는 정확히 한 번
        }

        /**
         * 401 재시도를 조회에만 건 이유를 고정한다. 청구는 401 이어도 본 호출을 다시 부르지 않는다 -
         * 재시도 판단은 결정적 merchant_uid 를 쥔 던닝의 몫이다(ARCHITECTURE 5, 6).
         */
        @Test
        @DisplayName("청구는 401 이어도 재시도하지 않는다 - 승인이 두 번 나가면 안 된다")
        void doesNotRetryChargeOnUnauthorized() throws Exception {
            AtomicInteger charges = new AtomicInteger();
            given(rest.exchange(anyString(), any(HttpMethod.class), any(HttpEntity.class), any(Class.class)))
                    .willAnswer(invocation -> {
                        String url = invocation.getArgument(0);
                        if (url.endsWith("/users/getToken")) {
                            return ResponseEntity.ok(newTokenResponse("test-token"));
                        }
                        charges.incrementAndGet();
                        throw new HttpClientErrorException(HttpStatus.UNAUTHORIZED);
                    });

            assertThatThrownBy(() -> gateway.chargeWithSavedMethod(
                            "cust_1",
                            "billing_1",
                            "rebill_10_20260808_1_100",
                            EXPECTED_AMOUNT,
                            "KRW",
                            "Subscription renewal"))
                    .isInstanceOf(PaymentGateway.ChargeException.class);

            assertThat(charges.get()).isEqualTo(1); // 청구는 정확히 한 번만 나갔다
        }
    }

    @Nested
    @DisplayName("verifyWebhookBasicValidation - 개발 환경 우회")
    class DevelopmentBypass {

        private String originalProfile;

        @BeforeEach
        void rememberProfile() {
            originalProfile = System.getProperty("spring.profiles.active");
        }

        @AfterEach
        void restoreProfile() {
            if (originalProfile == null) {
                System.clearProperty("spring.profiles.active");
            } else {
                System.setProperty("spring.profiles.active", originalProfile);
            }
        }

        @Test
        @DisplayName("dev 프로파일에서는 형식이 틀려도 통과시킨다 - 현재 동작")
        void devProfileBypassesValidation() {
            System.setProperty("spring.profiles.active", "dev");

            assertThat(gateway.verifyWebhookBasicValidation("garbage", Map.of()))
                    .isTrue();
        }

        /**
         * 우회는 dev/local 로만 한정돼야 한다. prod 에서 살아나면 위조 웹훅이 기본 검증을 그냥 통과한다.
         */
        @Test
        @DisplayName("prod 프로파일에서는 우회하지 않는다")
        void prodProfileDoesNotBypass() {
            System.setProperty("spring.profiles.active", "prod");

            assertThat(gateway.verifyWebhookBasicValidation("garbage", Map.of()))
                    .isFalse();
        }

        @Test
        @DisplayName("dev 프로파일이어도 본문이 비면 거부한다 - 우회는 본문 검사 뒤에 온다")
        void devProfileStillRejectsEmptyBody() {
            System.setProperty("spring.profiles.active", "dev");

            assertThat(gateway.verifyWebhookBasicValidation("", Map.of())).isFalse();
        }
    }
}
