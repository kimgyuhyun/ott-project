package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.willAnswer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.dto.MembershipSubscribeRequestDto;
import com.ottproject.ottbackend.dto.PaymentWebhookEventDto;
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.PaymentMethod;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.PaymentMethodType;
import com.ottproject.ottbackend.enums.PaymentProvider;
import com.ottproject.ottbackend.enums.PaymentStatus;
import com.ottproject.ottbackend.repository.MembershipPlanRepository;
import com.ottproject.ottbackend.repository.MyBatisSliceTestSupport;
import com.ottproject.ottbackend.repository.PaymentMethodRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 결제 결과가 구독에 반영되는 자리의 불변식 검증 (실제 PostgreSQL, 실제 매퍼 SQL, 실제 커밋)
 *
 * 무엇을 지키나
 * - 결제 1건은 구독 기간을 정확히 한 번만 바꾼다. 확정 경로(배치·웹훅·대사)의 도착 순서와 무관하다.
 * - 결제 결과는 그 결제가 가리키는 구독에만 반영되고, 새 구독 행이나 다른 구독을 건드리지 않는다.
 *
 * 왜 서비스를 모두 실물로 두나
 * - 결함이 PaymentCommandService 와 RecurringBillingService 와 MembershipCommandService 사이의 경계에 있다.
 *   어느 하나라도 목으로 바꾸면 "잘못된 서비스로 보냈다"가 보이지 않는다. 결제사 호출만 목이다.
 * - 환경 구성(마이그레이션 스키마, 트랜잭션 끄기, 시각 이동)은 RepayWhileActiveDoubleBillingTest 와 같다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 컨테이너 URL 을 쓰기 위해 자동 대체를 끈다
@Import({
    MyBatisSliceTestSupport.class, // 배치 대상 선정 SQL 을 실제 매퍼 XML 로 실행한다
    MembershipCommandService.class,
    RecurringBillingService.class,
    BillingAttemptRecorder.class,
    PaymentCommandService.class
})
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그. 컨테이너를 띄우는 값이 비싸서 편집 직후 되먹임용 실행에서는 뺀다.
@TestPropertySource(
        properties = {
            "spring.flyway.enabled=true",
            "spring.jpa.hibernate.ddl-auto=validate",
            // 서비스가 스스로 만드는 PENDING 결제의 createdAt 을 채운다(인터셉터 주석 참고)
            "spring.jpa.properties.hibernate.session_factory.interceptor="
                    + "com.ottproject.ottbackend.repository.SliceAuditTimestampInterceptor"
        })
@Transactional(propagation = Propagation.NOT_SUPPORTED) // @DataJpaTest 의 감싸는 트랜잭션을 끈다
class SubscriptionSettlementTest {

    @Container
    @SuppressWarnings("resource") // 컨테이너 수명은 Testcontainers 가 관리한다
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    /** 슬라이스에는 메트릭과 JSON 자동설정이 없다. */
    @TestConfiguration
    static class SliceBeans {
        @Bean
        MeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }
    }

    private static final long BASIC_PRICE = 9900L;
    private static final long PREMIUM_PRICE = 14900L;

    @Autowired
    private MembershipCommandService membershipCommandService;

    @Autowired
    private RecurringBillingService recurringBillingService;

    @Autowired
    private PaymentCommandService paymentCommandService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private MembershipPlanRepository planRepository;

    @Autowired
    private PaymentMethodRepository paymentMethodRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private PaymentGateway paymentGateway;

    @MockitoBean
    private MembershipNotificationService notificationService;

    @MockitoBean
    private BillingRetryPublisher billingRetryPublisher;

    @MockitoBean
    private PlayerProgressReadService playerProgressReadService;

    /** 결제사 저장수단 청구 호출 수 */
    private AtomicInteger charges;

    private String basic;
    private String premium;

    @BeforeEach
    void setUp() {
        // 롤백이 없으므로 직접 지운다. users/plans 를 참조하는 행(구독·결제·결제수단)이 CASCADE 로 함께 지워진다.
        jdbcTemplate.execute("TRUNCATE users, plans, idempotency_keys, outbox_events RESTART IDENTITY CASCADE");
        basic = planRepository
                .save(MembershipPlan.createBasicPlan("Basic", "설명", new Money(BASIC_PRICE, "KRW"), 1))
                .getCode();
        premium = planRepository
                .save(MembershipPlan.createPremiumPlan("Premium", "설명", new Money(PREMIUM_PRICE, "KRW"), 1, null))
                .getCode();
        charges = new AtomicInteger();
        givenCharge(() -> {});
    }

    // ===== 재청구 결제의 확정 순서 =====

    @Test
    @DisplayName("재청구 paid 웹훅이 결과 저장보다 먼저 와도 구독은 1개이고 1개월만 연장된다")
    void rebillWebhookBeforeResult_extendsOnce() {
        Long userId = expiredSubscriber("webhook-first@example.com");
        givenCharge(() -> webhook(rebillPayment(userId), PaymentStatus.SUCCEEDED)); // 청구 응답이 돌아오기 전에 웹훅이 온다

        recurringBillingService.runRecurringBilling();

        assertRenewedExactlyOnce(userId);
    }

    @Test
    @DisplayName("재청구 결과를 저장한 뒤 paid 웹훅이 와도 구독은 1개이고 1개월만 연장된다")
    void rebillWebhookAfterResult_extendsOnce() {
        Long userId = expiredSubscriber("result-first@example.com");

        recurringBillingService.runRecurringBilling();
        webhook(rebillPayment(userId), PaymentStatus.SUCCEEDED);

        assertRenewedExactlyOnce(userId);
    }

    @Test
    @DisplayName("재청구 응답이 타임아웃된 뒤 paid 웹훅이 오면 새 구독 대신 원래 구독을 1개월 연장한다")
    void rebillWebhookAfterTimeout_extendsOnce() {
        Long userId = expiredSubscriber("timeout@example.com");
        givenChargeTimesOut();

        recurringBillingService.runRecurringBilling();
        assertThat(paymentStatus(rebillPayment(userId))).as("재현 전제").isEqualTo("PENDING");
        webhook(rebillPayment(userId), PaymentStatus.SUCCEEDED);

        assertRenewedExactlyOnce(userId);
    }

    @ParameterizedTest
    @EnumSource(
            value = PaymentStatus.class,
            names = {"FAILED", "CANCELED"})
    @DisplayName("재청구 실패·취소 웹훅은 그 결제만 닫고 사용자의 활성 구독을 바꾸지 않는다")
    void rebillFailureWebhook_doesNotTouchActiveSubscription(PaymentStatus status) {
        Long userId = expiredSubscriber("other-active@example.com");
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling(); // 결과 불명 재청구가 PENDING 으로 남는다
        jdbcTemplate.update( // 그사이 사용자가 직접 결제해 구독이 유효해졌다
                "UPDATE subscriptions SET end_at = ?, next_billing_at = ? WHERE user_id = ?",
                LocalDateTime.now().plusMonths(1),
                LocalDateTime.now().plusMonths(1),
                userId);
        Map<String, Object> before = subscription(userId);

        webhook(rebillPayment(userId), status);

        assertThat(paymentStatus(rebillPayment(userId))).isEqualTo(status.name());
        assertThat(subscription(userId)).isEqualTo(before);
    }

    // ===== 배치가 뽑은 목록과 실제 상태의 차이 =====

    @Test
    @DisplayName("배치가 대상 목록을 뽑은 뒤 다른 경로가 갱신한 구독은 청구 계획을 만들지 않는다")
    void sweepSkipsSubscriptionRenewedAfterSelection() {
        Long userId = expiredSubscriber("stale-list@example.com");
        Long subscriptionId = (Long) subscription(userId).get("id");
        assertThat(recurringBillingService.prepareSweep(subscriptionId))
                .as("재현 전제: 도래한 구독은 계획이 나온다")
                .isNotNull();

        subscribe(userId, basic); // 목록에는 남아 있지만 이미 갱신됐다

        assertThat(recurringBillingService.prepareSweep(subscriptionId)).isNull();
    }

    // ===== 결과 불명으로 닫힌 재청구 =====

    @Test
    @DisplayName("결제사 장애로 CANCELED 로 닫힌 재청구는 끝난 시도로 보고 던닝으로 이어간다")
    void expiredUnknownCharge_continuesDunning() {
        Long userId = expiredSubscriber("outage@example.com");
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        paymentCommandService.expireUnpaidPending(rebillPayment(userId), LocalDateTime.now()); // 24시간 뒤 대사가 닫는다

        recurringBillingService.runRecurringBilling();

        Map<String, Object> sub = subscription(userId);
        assertThat(sub.get("status")).isEqualTo("PAST_DUE");
        assertThat(sub.get("retry_count")).isEqualTo(1);

        givenCharge(() -> {}); // 결제사가 복구됐다
        recurringBillingService.retryBilling((Long) sub.get("id"), 1);
        assertRenewedExactlyOnce(userId);
    }

    @Test
    @DisplayName("결과를 아직 모르는 재청구(PENDING)가 있으면 다시 청구하지 않고 구독도 바꾸지 않는다")
    void pendingUnknownCharge_stopsSweep() {
        Long userId = expiredSubscriber("pending@example.com");
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        Map<String, Object> before = subscription(userId);

        recurringBillingService.runRecurringBilling();

        assertThat(charges.get()).isEqualTo(1);
        assertThat(subscription(userId)).isEqualTo(before);
    }

    // ===== 만료 직후 재결제 =====

    @Test
    @DisplayName("만료됐지만 자동갱신이 켜진 구독을 재결제하면 새 행 대신 그 행을 결제한 플랜으로 지금부터 갱신한다")
    void repayRightAfterExpiry_renewsSameRow() {
        Long userId = expiredSubscriber("expired@example.com");

        subscribe(userId, premium);

        assertThat(subscriptionRows(userId)).as("구독 행 수").isEqualTo(1);
        assertThat(planCode(userId)).isEqualTo(premium);
        assertThat(endAt(userId)).isCloseTo(LocalDateTime.now().plusMonths(1), within(1, ChronoUnit.MINUTES));
        recurringBillingService.runRecurringBilling();
        assertThat(charges.get()).as("방금 결제한 기간의 추가 청구").isZero();
    }

    @Test
    @DisplayName("해지 예약으로 끝난 구독을 재구독하면 자동갱신이 켜진 새 구독이 생긴다")
    void resubscribeAfterScheduledCancellation_createsNewRow() {
        Long userId = subscriber("canceled@example.com");
        membershipCommandService.cancel(userId, null);
        expire(userId);

        subscribe(userId, basic);

        assertThat(subscriptionRows(userId)).isEqualTo(2);
        Map<String, Object> latest = jdbcTemplate.queryForMap(
                "SELECT * FROM subscriptions WHERE user_id = ? ORDER BY start_at DESC LIMIT 1", userId);
        assertThat(latest.get("auto_renew")).isEqualTo(true);
        assertThat(latest.get("cancel_at_period_end")).isEqualTo(false);
    }

    // ===== 픽스처와 측정 =====

    /** 기본 플랜을 구독했고 방금 만료돼 다음 배치의 청구 대상이 된 사용자 */
    private Long expiredSubscriber(String email) {
        Long userId = subscriber(email);
        expire(userId);
        return userId;
    }

    private void expire(Long userId) {
        jdbcTemplate.update(
                """
                UPDATE subscriptions
                   SET start_at = start_at - interval '1 month' - interval '1 day',
                       end_at = end_at - interval '1 month' - interval '1 day',
                       next_billing_at = next_billing_at - interval '1 month' - interval '1 day'
                 WHERE user_id = ?
                """,
                userId);
    }

    /** 결제수단이 있고 기본 플랜을 1개월 구독 중인 사용자 */
    private Long subscriber(String email) {
        User user = userRepository.save(User.createLocalUser(email, "encoded", "테스터"));
        PaymentMethod method = PaymentMethod.createPaymentMethod(
                user, PaymentProvider.IMPORT, PaymentMethodType.KAKAO_PAY, "cuid_" + email);
        method.applyListingOptions(true, 1, null);
        paymentMethodRepository.save(method);
        subscribe(user.getId(), basic);
        return user.getId();
    }

    private void subscribe(Long userId, String planCode) {
        MembershipSubscribeRequestDto dto = new MembershipSubscribeRequestDto();
        dto.planCode = planCode;
        membershipCommandService.subscribe(userId, dto);
    }

    /** 결제사가 청구를 승인한다. duringCall 은 결제사가 처리하는 동안(응답이 돌아오기 전에) 일어나는 일이다. */
    private void givenCharge(Runnable duringCall) {
        // given(mock.호출()) 형태로 다시 스텁하면 앞선 스텁이 한 번 실행돼 charges 가 오른다
        willAnswer(inv -> {
                    charges.incrementAndGet();
                    duringCall.run();
                    PaymentGateway.ChargeResult result = new PaymentGateway.ChargeResult();
                    result.providerPaymentId = "imp_1";
                    result.paidAt = LocalDateTime.now();
                    return result;
                })
                .given(paymentGateway)
                .chargeWithSavedMethod(anyString(), anyString(), anyString(), anyLong(), anyString(), any());
    }

    private void givenChargeTimesOut() {
        willAnswer(inv -> {
                    charges.incrementAndGet();
                    throw new PaymentGateway.ChargeException(
                            PaymentGateway.FailureType.AMBIGUOUS, "NO_RESPONSE", "응답 없음");
                })
                .given(paymentGateway)
                .chargeWithSavedMethod(anyString(), anyString(), anyString(), anyLong(), anyString(), any());
    }

    /** 선재검증을 통과한 웹훅이 상태에 반영되는 지점을 그대로 부른다 */
    private void webhook(Long paymentId, PaymentStatus status) {
        PaymentWebhookEventDto event = new PaymentWebhookEventDto();
        event.eventId = "evt_" + paymentId + "_" + status;
        event.providerPaymentId = "imp_1";
        event.status = status;
        event.occurredAt = LocalDateTime.now();
        paymentCommandService.applyWebhookEvent(paymentId, event);
    }

    private Long rebillPayment(Long userId) {
        return jdbcTemplate.queryForObject(
                "SELECT max(id) FROM payments WHERE user_id = ? AND provider_session_id LIKE 'rebill_%'",
                Long.class, userId);
    }

    private String paymentStatus(Long paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payments WHERE id = ?", String.class, paymentId);
    }

    /** 사용자의 유일한 구독 행. 행이 둘 이상이면 예외로 실패한다. */
    private Map<String, Object> subscription(Long userId) {
        return jdbcTemplate.queryForMap("SELECT * FROM subscriptions WHERE user_id = ?", userId);
    }

    private int subscriptionRows(Long userId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM subscriptions WHERE user_id = ?", Integer.class, userId);
    }

    private String planCode(Long userId) {
        return jdbcTemplate.queryForObject(
                "SELECT p.code FROM subscriptions s JOIN plans p ON p.id = s.plan_id WHERE s.user_id = ?",
                String.class,
                userId);
    }

    private LocalDateTime endAt(Long userId) {
        return jdbcTemplate.queryForObject(
                "SELECT max(end_at) FROM subscriptions WHERE user_id = ?", LocalDateTime.class, userId);
    }

    private void assertRenewedExactlyOnce(Long userId) {
        assertThat(paymentStatus(rebillPayment(userId))).isEqualTo("SUCCEEDED");
        assertThat(subscriptionRows(userId)).as("구독 행 수").isEqualTo(1);
        assertThat(subscription(userId).get("status")).isEqualTo("ACTIVE");
        assertThat(endAt(userId))
                .as("지금부터 1개월")
                .isCloseTo(LocalDateTime.now().plusMonths(1), within(1, ChronoUnit.MINUTES));
    }
}
