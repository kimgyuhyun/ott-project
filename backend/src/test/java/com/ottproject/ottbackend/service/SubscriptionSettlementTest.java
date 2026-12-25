package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.dto.MembershipCancelMembershipRequestDto;
import com.ottproject.ottbackend.dto.MembershipPlanChangeRequestDto;
import com.ottproject.ottbackend.dto.MembershipSubscribeRequestDto;
import com.ottproject.ottbackend.dto.PaymentCheckoutCreateRequestDto;
import com.ottproject.ottbackend.dto.PaymentSucceededEventDto;
import com.ottproject.ottbackend.dto.PaymentWebhookEventDto;
import com.ottproject.ottbackend.dto.ProrationPaymentRequestDto;
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.PaymentMethod;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.MethodBeforeAdvice;
import org.springframework.aop.framework.Advised;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 결제 결과가 구독에 반영되는 자리의 불변식 검증 (실제 PostgreSQL, 실제 매퍼 SQL, 실제 커밋)
 *
 * 무엇을 지키나
 * - 결제 1건은 구독 기간을 정확히 한 번만 바꾼다. 확정 경로(배치·웹훅·대사)의 도착 순서와 무관하다.
 * - 결제 결과는 그 결제가 가리키는 구독에만 반영되고, 새 구독 행이나 다른 구독을 건드리지 않는다.
 * - 결제사가 승인한 차액은 확정 요청이 오지 않아도 구독에 반영되거나 전액 환불된다.
 * - 구독을 바꾸는 경로는 동시에 커밋된 다른 경로의 변경을 덮어쓰지 않는다.
 * - 결제 1건을 환불하면 그 결제가 준 것(기간 또는 플랜)만 한 번 되돌린다.
 * - 자동 청구와 직접 결제가 겹치면 하나만 구독에 반영되고 나머지는 전액 환불된다.
 * - 구독에 반영할 수 없는 차액(두 번 냈거나 구독이 끝난 뒤 낸 것)은 전액 환불되고, 그 환불은 구독을 바꾸지 않는다.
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
    MembershipEligibilityService.class,
    MembershipReadService.class,
    RecurringBillingService.class,
    BillingAttemptRecorder.class,
    PaymentCommandService.class,
    ProrationPaymentService.class,
    PaymentReconciliationService.class,
    AdminSubscriptionService.class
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

        /** 아웃박스 이벤트를 만드는 순간은 확정 트랜잭션이 구독을 바꾼 뒤 커밋하기 전이다. 경합을 끼워 넣는 자리로 쓴다. */
        @Bean
        ObjectMapper objectMapper() {
            ObjectMapper mapper = new ObjectMapper() {
                @Override
                public String writeValueAsString(Object value) throws JsonProcessingException {
                    beforeOutbox.get().run();
                    return super.writeValueAsString(value);
                }
            };
            mapper.findAndRegisterModules();
            return mapper;
        }
    }

    private static final AtomicReference<Runnable> beforeOutbox = new AtomicReference<>(() -> {});

    private static final long BASIC_PRICE = 9900L;
    private static final long PREMIUM_PRICE = 14900L;
    private static final String KEY_1 = "00000000-0000-0000-0000-000000000001";
    private static final String KEY_2 = "00000000-0000-0000-0000-000000000002";

    @Autowired
    private MembershipCommandService membershipCommandService;

    @Autowired
    private MembershipEligibilityService membershipEligibilityService;

    @Autowired
    private MembershipReadService membershipReadService;

    @Autowired
    private RecurringBillingService recurringBillingService;

    @Autowired
    private BillingAttemptRecorder attemptRecorder;

    @Autowired
    private PaymentCommandService paymentCommandService;

    @Autowired
    private ProrationPaymentService prorationPaymentService;

    @Autowired
    private PaymentReconciliationService paymentReconciliationService;

    @Autowired
    private AdminSubscriptionService adminSubscriptionService;

    @Autowired
    private PlatformTransactionManager transactionManager;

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
    @DisplayName("결제사가 취소로 답해 CANCELED 로 닫힌 재청구는 끝난 시도로 보고 던닝으로 이어간다")
    void canceledUnknownCharge_continuesDunning() {
        Long userId = expiredSubscriber("outage@example.com");
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        givenGatewayRecord(PaymentGateway.ReconcileStatus.CANCELLED, BASIC_PRICE);
        createdMinutesAgo(rebillPayment(userId), 6);
        paymentReconciliationService.reconcilePendingPayments();
        assertThat(paymentStatus(rebillPayment(userId))).as("재현 전제").isEqualTo("CANCELED");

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

    // ===== 구독을 바꾸는 경로의 행 락 =====

    /**
     * 구독 행을 고치는 다른 트랜잭션이 커밋하기 직전에 각 경로가 들어온 상황이다.
     * MembershipSubscription 은 전체 컬럼을 UPDATE 하므로, 락 없이 읽은 경로는 상대가 커밋한 값을 자기가 읽어둔
     * 옛 값으로 되돌린다. 상대의 변경은 어느 경로도 쓰지 않는 max_retry 로 표시한다.
     */
    @ParameterizedTest
    @EnumSource(SubscriptionWriter.class)
    @DisplayName("구독을 바꾸는 경로는 동시에 커밋된 다른 변경을 덮어쓰지 않는다")
    void writerKeepsConcurrentChange(SubscriptionWriter writer) throws Exception {
        Long userId = subscriber("lock@example.com");
        Runnable path = writerPath(writer, userId);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> running = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbcTemplate.update("UPDATE subscriptions SET max_retry = 7 WHERE user_id = ?", userId);
                Future<?> started = pool.submit(path);
                awaitLockWaitOrDone(started);
                return started;
            });
            running.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(subscription(userId).get("max_retry")).as("동시에 커밋된 변경").isEqualTo(7);
    }

    enum SubscriptionWriter {
        CONFIRM_PRORATION,
        WEBHOOK_CANCELED,
        WEBHOOK_REFUNDED,
        CONFIRM_REFUNDED,
        SUBSCRIBE,
        RESUME,
        CHANGE_PLAN,
        CANCEL_SCHEDULED_CHANGE,
        WITHDRAWAL,
        APPLY_SCHEDULED_CHANGE,
        ADMIN_REFUND_REPAIR
    }

    /** 경로가 요구하는 사전 상태를 만들고, 락 경합 속에서 부를 호출을 돌려준다. */
    private Runnable writerPath(SubscriptionWriter writer, Long userId) {
        switch (writer) {
            case CONFIRM_PRORATION -> {
                Long paymentId = prorationCheckout(userId);
                return () -> prorationPaymentService.confirmProrationPayment(userId, paymentId, "imp_1");
            }
            case WEBHOOK_CANCELED -> {
                Long paymentId = checkoutPayment(userId, "SUCCEEDED");
                return () -> webhook(paymentId, PaymentStatus.CANCELED);
            }
            case WEBHOOK_REFUNDED -> {
                Long paymentId = checkoutPayment(userId, "SUCCEEDED");
                return () -> webhook(paymentId, PaymentStatus.REFUNDED);
            }
            case CONFIRM_REFUNDED -> {
                Long paymentId = checkoutPayment(userId, "SUCCEEDED");
                return () -> paymentCommandService.confirmRefunded(paymentId, BASIC_PRICE, LocalDateTime.now());
            }
            case SUBSCRIBE -> {
                return () -> subscribe(userId, basic);
            }
            case RESUME -> {
                membershipCommandService.cancel(userId, null);
                return () -> membershipCommandService.resume(userId);
            }
            case CHANGE_PLAN -> {
                jdbcTemplate.update(
                        "UPDATE subscriptions SET plan_id = (SELECT id FROM plans WHERE code = ?) WHERE user_id = ?",
                        premium,
                        userId);
                return () -> scheduleDowngrade(userId);
            }
            case CANCEL_SCHEDULED_CHANGE -> {
                writerPath(SubscriptionWriter.CHANGE_PLAN, userId).run();
                return () -> membershipCommandService.cancelScheduledPlanChange(userId);
            }
            case WITHDRAWAL -> {
                return () -> membershipCommandService.cancelImmediatelyForWithdrawal(userId);
            }
            case APPLY_SCHEDULED_CHANGE -> {
                writerPath(SubscriptionWriter.CHANGE_PLAN, userId).run();
                expire(userId);
                Long subscriptionId = (Long) subscription(userId).get("id");
                return () -> recurringBillingService.applyScheduledPlanChange(subscriptionId);
            }
            case ADMIN_REFUND_REPAIR -> {
                checkoutPayment(userId, "REFUNDED");
                return () -> adminSubscriptionService.cancelSubscriptionsForRefundedPayments();
            }
        }
        throw new IllegalStateException("정의되지 않은 경로: " + writer);
    }

    @Test
    @DisplayName("차액 결제 확정과 해지가 겹쳐도 해지가 사라지지 않는다")
    void cancelDuringProrationConfirm_survives() throws Exception {
        Long userId = subscriber("cancel-race@example.com");
        Long paymentId = prorationCheckout(userId);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicReference<Future<?>> cancel = new AtomicReference<>();
        beforeOutbox.set(
                () -> { // 확정이 구독을 읽고 플랜을 바꾼 뒤, 커밋하기 전
                    cancel.set(pool.submit(() -> membershipCommandService.cancel(userId, null)));
                    awaitLockWaitOrDone(cancel.get());
                });
        try {
            prorationPaymentService.confirmProrationPayment(userId, paymentId, "imp_1");
            cancel.get().get(10, TimeUnit.SECONDS);
        } finally {
            beforeOutbox.set(() -> {});
            pool.shutdownNow();
        }

        Map<String, Object> sub = subscription(userId);
        assertThat(planCode(userId)).isEqualTo(premium);
        assertThat(sub.get("cancel_at_period_end")).as("말일 해지 예약").isEqualTo(true);
        assertThat(sub.get("auto_renew")).as("자동갱신").isEqualTo(false);
    }

    /**
     * 락 순서는 payments → users → subscriptions 다. 앞 순서의 행을 기다리는 동안 뒤 순서의 행을 쥐고 있으면
     * 재결제 확정(users 를 쥐고 subscriptions 를 기다림)과 서로를 기다린다.
     */
    @Test
    @DisplayName("탈퇴 해지는 사용자 행을 먼저 잠근다 - 사용자 행을 기다리는 동안 구독 행을 쥐지 않는다")
    void withdrawalLocksUserBeforeSubscription() throws Exception {
        Long userId = subscriber("order-user@example.com");

        assertSubscriptionFreeWhileWaitingFor(
                "SELECT id FROM users WHERE id = " + userId + " FOR UPDATE",
                userId,
                () -> membershipCommandService.cancelImmediatelyForWithdrawal(userId));
    }

    @Test
    @DisplayName("예약된 플랜 변경 적용은 사용자·플랜 행을 잠그지 않고, 안내 메일에 쓸 연관을 채워 돌려준다")
    void planChangeLocksOnlySubscription() {
        Long userId = subscriber("join-lock@example.com");
        writerPath(SubscriptionWriter.CHANGE_PLAN, userId).run();
        expire(userId);
        Long subscriptionId = (Long) subscription(userId).get("id");

        MembershipSubscription applied = new TransactionTemplate(transactionManager).execute(tx -> {
            MembershipSubscription sub = recurringBillingService.applyScheduledPlanChange(subscriptionId);
            // 잠겨 있으면 NOWAIT 가 예외를 던진다
            observer().queryForList("SELECT id FROM users FOR NO KEY UPDATE NOWAIT");
            observer().queryForList("SELECT id FROM plans FOR NO KEY UPDATE NOWAIT");
            return sub;
        });

        assertThat(applied.getUser().getEmail()).isEqualTo("join-lock@example.com");
        assertThat(applied.getMembershipPlan().getCode()).isEqualTo(basic);
    }

    @Test
    @DisplayName("재청구 결과 확정은 결제 행을 먼저 잠근다 - 결제 행을 기다리는 동안 구독 행을 쥐지 않는다")
    void finishChargeLocksPaymentBeforeSubscription() throws Exception {
        Long userId = expiredSubscriber("order-payment@example.com");
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        Long paymentId = rebillPayment(userId);
        PaymentGateway.ChargeResult result = new PaymentGateway.ChargeResult();
        result.providerPaymentId = "imp_1";
        result.paidAt = LocalDateTime.now();
        Long subscriptionId = (Long) subscription(userId).get("id");

        assertSubscriptionFreeWhileWaitingFor(
                "SELECT id FROM payments WHERE id = " + paymentId + " FOR UPDATE",
                userId,
                () -> recurringBillingService.finishCharge(
                        subscriptionId,
                        RecurringBillingService.ChargeOutcome.charged(paymentId, result),
                        LocalDateTime.now()));
        assertRenewedExactlyOnce(userId);
    }

    @Test
    @DisplayName("다른 트랜잭션이 결제 행을 오래 쥐면 웹훅 반영은 무한히 기다리지 않고 실패한다")
    void lockWaitIsBounded() throws Exception {
        Long userId = subscriber("bounded@example.com");
        Long paymentId = checkoutPayment(userId, "PENDING");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Throwable failure = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbcTemplate.queryForList("SELECT id FROM payments WHERE id = ? FOR UPDATE", paymentId);
                Future<?> blocked = pool.submit(() -> webhook(paymentId, PaymentStatus.SUCCEEDED));
                return catchThrowable(() -> blocked.get(15, TimeUnit.SECONDS));
            });
            assertThat(failure).hasCauseInstanceOf(PessimisticLockingFailureException.class);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("거절된 재청구를 반영하기 전에 재결제로 갱신된 구독은 연체로 되돌리지 않는다")
    void declinedChargeAfterRepay_keepsRenewedSubscription() {
        Long userId = expiredSubscriber("declined-late@example.com");
        Long subscriptionId = (Long) subscription(userId).get("id");
        subscribe(userId, basic); // 결제사가 거절을 돌려주는 동안 사용자가 직접 결제했다
        Map<String, Object> before = subscription(userId);

        recurringBillingService.finishCharge(
                subscriptionId,
                RecurringBillingService.ChargeOutcome.declined("CARD_DECLINED", "카드 거절"),
                LocalDateTime.now());

        assertThat(subscription(userId)).isEqualTo(before);
    }

    // ===== 일반 결제 확정으로 들어온 전용 경로 결제 =====

    @Test
    @DisplayName("차액 결제는 일반 결제 확정으로 처리되지 않고, 전용 확정은 그대로 된다")
    void prorationIsRejectedByCheckoutConfirm() {
        Long userId = subscriber("proration-confirm@example.com");
        Long paymentId = prorationCheckout(userId);
        Map<String, Object> before = subscription(userId);
        LocalDateTime endBefore = endAt(userId);

        assertThat(checkoutConfirmStatus(userId, paymentId)).isEqualTo(400);

        assertThat(paymentStatus(paymentId)).isEqualTo("PENDING");
        assertThat(subscription(userId)).isEqualTo(before);

        completeProration(userId, paymentId, "imp_1");

        assertThat(checkoutConfirmStatus(userId, paymentId)).as("이미 확정된 차액").isEqualTo(400);
        assertThat(planCode(userId)).isEqualTo(premium);
        assertThat(endAt(userId)).isEqualTo(endBefore);
    }

    @Test
    @DisplayName("재청구 결제는 일반 결제 확정으로 처리되지 않는다")
    void rebillIsRejectedByCheckoutConfirm() {
        Long userId = expiredSubscriber("rebill-confirm@example.com");
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        Map<String, Object> before = subscription(userId);

        assertThat(checkoutConfirmStatus(userId, rebillPayment(userId))).isEqualTo(400);

        assertThat(paymentStatus(rebillPayment(userId))).isEqualTo("PENDING");
        assertThat(subscription(userId)).isEqualTo(before);
    }

    // ===== 차액 결제 서비스 값 =====

    @ParameterizedTest
    @ValueSource(strings = {"kakao\",\"currentPlanCode\":\"PREMIUM", "kakao\"", "없는결제사"})
    @DisplayName("차액 결제의 결제 서비스가 목록에 없으면 400 이고 결제를 만들지 않는다")
    void prorationCheckoutRejectsUnknownPaymentService(String paymentService) {
        Long userId = subscriber("unknown-service@example.com");
        ProrationPaymentRequestDto request = prorationRequest(KEY_1);
        request.setPaymentService(paymentService);

        assertThat(checkoutStatus(userId, request)).isEqualTo(400);

        assertThat(prorationPayments()).isZero();
        verify(paymentGateway, never()).prepare(any(), anyLong());
    }

    @ParameterizedTest
    @CsvSource(
            nullValues = "null",
            value = {
                "null, kakaopay.TC0ONETIME",
                "' ', kakaopay.TC0ONETIME",
                "kakao, kakaopay.TC0ONETIME",
                "' Toss ', tosspay.TC0ONETIME",
                "nice, nice.TC0ONETIME"
            })
    @DisplayName("결제 서비스는 결제창만 정하고, 결제에 저장되는 정보는 어느 서비스든 같다")
    void paymentServiceOnlySelectsCheckoutWindow(String paymentService, String expectedPg) {
        Long userId = subscriber("known-service@example.com");
        ProrationPaymentRequestDto request = prorationRequest(KEY_1);
        request.setPaymentService(paymentService);

        Map<String, Object> response = prorationPaymentService.createProrationCheckout(userId, request);

        assertThat(response.get("pg")).isEqualTo(expectedPg);
        assertThat(jdbcTemplate.queryForObject(
                        "SELECT metadata FROM payments WHERE id = ?", String.class, response.get("paymentId")))
                .isEqualTo("{\"type\":\"proration\",\"currentPlanCode\":\"%s\",\"targetPlanCode\":\"%s\"}"
                        .formatted(basic, premium));
    }

    // ===== 차액 결제 이중 납부 =====

    @Test
    @DisplayName("차액 결제창을 같은 키로 다시 열면 첫 응답을 돌려주고 결제는 하나만 생긴다")
    void prorationCheckoutReplaysFirstResponse() {
        Long userId = subscriber("replay@example.com");

        Map<String, Object> first = prorationPaymentService.createProrationCheckout(userId, prorationRequest(KEY_1));
        Map<String, Object> replayed = prorationPaymentService.createProrationCheckout(userId, prorationRequest(KEY_1));

        assertThat(replayed.get("providerSessionId")).isEqualTo(first.get("providerSessionId"));
        assertThat(((Number) replayed.get("paymentId")).longValue()).isEqualTo(first.get("paymentId"));
        assertThat(replayed.get("pg")).isEqualTo(first.get("pg"));
        assertThat(prorationPayments()).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 키의 차액 결제 요청이 동시에 와도 결제는 하나만 생기고 둘 다 같은 응답을 받는다")
    void concurrentProrationCheckoutWithSameKey_createsOnePayment() throws Exception {
        Long userId = subscriber("replay-race@example.com");
        ExecutorService pool = Executors.newSingleThreadExecutor();
        AtomicReference<Future<Map<String, Object>>> second = new AtomicReference<>();
        willAnswer(
                        invocation -> { // 첫 요청이 결제사에 사전 등록하는 동안 두 번째 요청이 온다
                            if (second.get() == null) {
                                second.set(pool.submit(() -> prorationPaymentService.createProrationCheckout(
                                        userId, prorationRequest(KEY_1))));
                                awaitLockWaitOrDone(second.get());
                            }
                            return null;
                        })
                .given(paymentGateway)
                .prepare(any(), anyLong());
        try {
            Map<String, Object> first =
                    prorationPaymentService.createProrationCheckout(userId, prorationRequest(KEY_1));
            assertThat(second.get().get(10, TimeUnit.SECONDS).get("providerSessionId"))
                    .isEqualTo(first.get("providerSessionId"));
        } finally {
            pool.shutdownNow();
        }
        assertThat(prorationPayments()).isEqualTo(1);
    }

    @Test
    @DisplayName("차액 결제 멱등키가 없거나 UUID 가 아니면 400, 다른 내용이면 422, 남의 키면 409 이고 결제를 만들지 않는다")
    void prorationCheckoutRejectsUnusableKey() {
        Long userId = subscriber("key-owner@example.com");
        Long otherId = subscriber("key-other@example.com");
        prorationPaymentService.createProrationCheckout(userId, prorationRequest(KEY_1));
        ProrationPaymentRequestDto otherContent = prorationRequest(KEY_1);
        otherContent.setPaymentService("toss");

        assertThat(checkoutStatus(userId, prorationRequest(null))).isEqualTo(400);
        assertThat(checkoutStatus(userId, prorationRequest("not-a-uuid"))).isEqualTo(400);
        assertThat(checkoutStatus(userId, otherContent)).isEqualTo(422);
        assertThat(checkoutStatus(otherId, prorationRequest(KEY_1))).isEqualTo(409);
        assertThat(prorationPayments()).isEqualTo(1);
    }

    @Test
    @DisplayName("탭 두 개에서 차액을 두 번 내면 두 번째 차액은 전액 환불되고 구독은 그대로다")
    void secondProrationPayment_isRefunded() {
        Long userId = subscriber("two-tabs@example.com");
        Long first = prorationCheckout(userId, KEY_1);
        Long second = prorationCheckout(userId, KEY_2);
        completeProration(userId, first, "imp_1");
        Map<String, Object> before = subscription(userId);
        List<String> claimAtRefundCall = new ArrayList<>();
        givenRefund(() -> claimAtRefundCall.add(refundClaimStatus(second)));

        Map<String, Object> response = completeProration(userId, second, "imp_2");

        assertThat(claimAtRefundCall).as("환불 호출 시점에 커밋돼 있는 시도 기록").containsExactly("CLAIMED");
        verify(paymentGateway).issueRefund("imp_2", prorationAmount(second));
        assertThat(paymentStatus(second)).isEqualTo("REFUNDED");
        assertThat(refundClaimStatus(second)).isEqualTo("CONFIRMED");
        assertThat(paymentStatus(first)).isEqualTo("SUCCEEDED");
        assertThat(subscription(userId)).isEqualTo(before);
        assertThat(response.get("success")).isEqualTo(false);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class))
                .as("영수증 메일")
                .isEqualTo(1);
    }

    @ParameterizedTest
    @EnumSource(MembershipSubscriptionStatus.class)
    @DisplayName("결제창이 열린 동안 구독이 끝나면 낸 차액은 전액 환불되고 구독은 그대로다")
    void prorationPaidAfterSubscriptionEnded_isRefunded(MembershipSubscriptionStatus endedAs) {
        Long userId = subscriber("ended@example.com");
        Long paymentId = prorationCheckout(userId);
        expire(userId);
        jdbcTemplate.update("UPDATE subscriptions SET status = ? WHERE user_id = ?", endedAs.name(), userId);
        Map<String, Object> before = subscription(userId);
        List<String> claimAtRefundCall = new ArrayList<>();
        givenRefund(() -> claimAtRefundCall.add(refundClaimStatus(paymentId)));

        Map<String, Object> response = completeProration(userId, paymentId, "imp_1");

        assertThat(claimAtRefundCall).as("환불 호출 시점에 커밋돼 있는 시도 기록").containsExactly("CLAIMED");
        verify(paymentGateway).issueRefund("imp_1", prorationAmount(paymentId));
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(subscription(userId)).isEqualTo(before);
        assertThat(response.get("success")).isEqualTo(false);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class))
                .as("영수증 메일")
                .isZero();
    }

    @ParameterizedTest
    @EnumSource(
            value = PaymentGateway.RefundStatus.class,
            names = {"NOT_REFUNDED", "REFUNDED"})
    @DisplayName("이중 납부 환불의 결과를 모르면 대사가 끝까지 마무리하고, 구독은 그대로다")
    void unsettledDuplicateRefund_isFinishedByReconciliation(PaymentGateway.RefundStatus actual) {
        Long userId = subscriber("refund-timeout@example.com");
        Long first = prorationCheckout(userId, KEY_1);
        Long second = prorationCheckout(userId, KEY_2);
        completeProration(userId, first, "imp_1");
        Map<String, Object> before = subscription(userId);
        givenRefund(() -> {
            throw new IllegalStateException("read timed out");
        });
        completeProration(userId, second, "imp_2");
        assertThat(paymentStatus(second)).as("재현 전제").isEqualTo("SUCCEEDED");
        AtomicInteger refunds = new AtomicInteger();
        givenRefund(refunds::incrementAndGet);
        staleRefundClaims();

        given(paymentGateway.findRefundStatus("imp_2", sessionId(second)))
                .willReturn(PaymentGateway.RefundStatus.UNKNOWN);
        paymentReconciliationService.reconcileStaleRefundClaims();
        assertThat(refundClaimStatus(second)).as("판정 불가면 시도 기록을 유지한다").isEqualTo("CLAIMED");
        assertThat(refunds).hasValue(0);

        given(paymentGateway.findRefundStatus("imp_2", sessionId(second))).willReturn(actual);
        paymentReconciliationService.reconcileStaleRefundClaims();

        assertThat(refunds).hasValue(actual == PaymentGateway.RefundStatus.NOT_REFUNDED ? 1 : 0);
        assertThat(paymentStatus(second)).isEqualTo("REFUNDED");
        assertThat(refundClaimStatus(second)).isEqualTo("CONFIRMED");
        assertThat(subscription(userId)).isEqualTo(before);
    }

    // ===== 이용 중인 멤버십과 다른 플랜을 또 낸 결제 =====

    /** 결제창에서 끝난 체크아웃 결제가 확정되는 경로 */
    enum ConfirmPath {
        CLIENT,
        WEBHOOK,
        RECONCILIATION,
        EXPIRED_RECONCILIATION
    }

    private void confirmCheckout(ConfirmPath path, Long userId, Long paymentId) {
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willReturn(true);
        given(paymentGateway.verifyWebhookBasicValidation(any(), any())).willReturn(true);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, prorationAmount(paymentId));
        switch (path) {
            case CLIENT -> paymentCommandService.completePayment(userId, paymentId, "imp_1");
            case WEBHOOK ->
                paymentCommandService.processWebhook(
                        new HttpHeaders(),
                        "{\"imp_uid\":\"imp_1\",\"merchant_uid\":\"" + sessionId(paymentId)
                                + "\",\"status\":\"paid\"}");
            case RECONCILIATION -> {
                createdMinutesAgo(paymentId, 6);
                paymentReconciliationService.reconcilePendingPayments();
            }
            case EXPIRED_RECONCILIATION -> {
                createdMinutesAgo(paymentId, 25 * 60);
                paymentReconciliationService.reconcilePendingPayments();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(ConfirmPath.class)
    @DisplayName("이용 중인 멤버십과 다른 플랜을 또 결제하면 어느 경로로 확정돼도 구독은 그대로이고 한 번만 전액 환불된다")
    void otherPlanPayment_isRefunded(ConfirmPath path) {
        Long userId = subscriber("other-plan@example.com");
        Long paymentId = openCheckout(userId, premium);
        Map<String, Object> before = subscription(userId);
        List<String> claimAtRefundCall = new ArrayList<>();
        givenRefund(() -> claimAtRefundCall.add(refundClaimStatus(paymentId)));

        Throwable first = catchThrowable(() -> confirmCheckout(path, userId, paymentId));
        Throwable second = catchThrowable(() -> confirmCheckout(path, userId, paymentId));

        assertThat(claimAtRefundCall).as("환불 호출 시점에 커밋돼 있는 시도 기록").containsExactly("CLAIMED");
        verify(paymentGateway).issueRefund("imp_1", prorationAmount(paymentId));
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(refundClaimStatus(paymentId)).isEqualTo("CONFIRMED");
        assertThat(subscription(userId)).isEqualTo(before);
        assertThat(receipts()).isZero();
        verify(paymentGateway, never()).hasBillingKey(any());
        if (path == ConfirmPath.CLIENT) {
            assertRefundConflict(first);
            assertRefundConflict(second);
        } else {
            assertThat(first).isNull();
            assertThat(second).isNull();
        }
    }

    @Test
    @DisplayName("프리미엄을 이용하는 동안 베이직을 결제해도 프리미엄 기간이 늘지 않고 전액 환불된다")
    void cheaperPlanPayment_doesNotExtendPremium() {
        Long userId = subscriber("cheaper-plan@example.com", premium);
        Long paymentId = openCheckout(userId, basic);
        Map<String, Object> before = subscription(userId);
        givenRefund(() -> {});

        assertRefundConflict(catchThrowable(() -> confirmCheckout(ConfirmPath.CLIENT, userId, paymentId)));

        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(subscription(userId)).isEqualTo(before);
    }

    @ParameterizedTest
    @EnumSource(ConfirmPath.class)
    @DisplayName("이용 중인 멤버십과 같은 플랜을 또 결제하면 환불하지 않고 한 달 연장한다")
    void samePlanPayment_extends(ConfirmPath path) {
        Long userId = subscriber("same-plan@example.com");
        LocalDateTime before = endAt(userId);
        Long paymentId = openCheckout(userId, basic);

        confirmCheckout(path, userId, paymentId);

        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
        assertThat(endAt(userId)).isEqualTo(before.plusMonths(1));
        assertThat(receipts()).isEqualTo(1);
        verify(paymentGateway, never()).issueRefund(any(), anyLong());
    }

    @Test
    @DisplayName("다른 플랜 결제의 확정이 동시에 여러 번 와도 환불은 한 번뿐이고 구독은 그대로다")
    void concurrentConfirmsOfOtherPlanPayment_refundOnce() throws Exception {
        Long userId = subscriber("other-plan-race@example.com");
        Long paymentId = openCheckout(userId, premium);
        createdMinutesAgo(paymentId, 6);
        Map<String, Object> before = subscription(userId);
        AtomicInteger refunds = new AtomicInteger();
        givenRefund(refunds::incrementAndGet);
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willReturn(true);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, prorationAmount(paymentId));
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Throwable>> confirms = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbcTemplate.queryForList("SELECT id FROM payments WHERE id = ? FOR UPDATE", paymentId);
                List<Future<Throwable>> started = new ArrayList<>();
                Runnable client = () -> paymentCommandService.completePayment(userId, paymentId, "imp_1");
                for (Runnable confirm : List.<Runnable>of(
                        client,
                        client,
                        () -> webhook(paymentId, PaymentStatus.SUCCEEDED),
                        () -> paymentCommandService.reconcilePending(paymentId))) {
                    started.add(pool.submit(() -> catchThrowable(confirm::run)));
                }
                awaitLockWaiters(4);
                return started;
            });
            assertRefundConflict(confirms.get(0).get(20, TimeUnit.SECONDS));
            assertRefundConflict(confirms.get(1).get(20, TimeUnit.SECONDS));
            assertThat(confirms.get(2).get(20, TimeUnit.SECONDS)).isNull();
            assertThat(confirms.get(3).get(20, TimeUnit.SECONDS)).isNull();
        } finally {
            pool.shutdownNow();
        }
        // webhook() 은 상태 반영까지만 부르므로, 그쪽이 먼저 확정했으면 환불은 대사가 이어받는다
        staleRefundClaims();
        given(paymentGateway.findRefundStatus("imp_1", sessionId(paymentId)))
                .willReturn(PaymentGateway.RefundStatus.NOT_REFUNDED);
        paymentReconciliationService.reconcileStaleRefundClaims();

        assertThat(refunds).hasValue(1);
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(subscription(userId)).isEqualTo(before);
        assertThat(receipts()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("재검증하는 동안 대사가 다른 플랜 결제의 환불까지 끝내면 다시 지급하지 않고 환불 안내를 돌려준다")
    void otherPlanPaymentRefundedDuringVerification_isNotProvisioned(boolean verified) {
        Long userId = subscriber("other-plan-verify@example.com");
        Long paymentId = openCheckout(userId, premium);
        createdMinutesAgo(paymentId, 6);
        Map<String, Object> before = subscription(userId);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, prorationAmount(paymentId));
        givenRefund(() -> {});
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willAnswer(invocation -> {
            paymentReconciliationService.reconcilePendingPayments();
            return verified; // 취소가 반영된 뒤에 조회했으면 false
        });

        Throwable thrown = catchThrowable(() -> paymentCommandService.completePayment(userId, paymentId, "imp_1"));

        assertRefundConflict(thrown);
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(subscription(userId)).isEqualTo(before);
        assertThat(receipts()).isZero();
        verify(paymentGateway, times(1)).issueRefund(any(), anyLong());
    }

    @ParameterizedTest
    @EnumSource(
            value = PaymentGateway.RefundStatus.class,
            names = {"NOT_REFUNDED", "REFUNDED"})
    @DisplayName("다른 플랜 결제의 환불 결과를 모르면 다시 확정해도 환불을 또 부르지 않고, 대사가 끝까지 마무리한다")
    void unsettledOtherPlanRefund_isFinishedByReconciliation(PaymentGateway.RefundStatus actual) {
        Long userId = subscriber("other-plan-timeout@example.com");
        Long paymentId = openCheckout(userId, premium);
        Map<String, Object> before = subscription(userId);
        givenRefund(() -> {
            throw new IllegalStateException("read timed out");
        });

        assertRefundConflict(catchThrowable(() -> confirmCheckout(ConfirmPath.CLIENT, userId, paymentId)));
        assertRefundConflict(catchThrowable(() -> confirmCheckout(ConfirmPath.CLIENT, userId, paymentId)));
        Throwable userRefund = catchThrowable(() -> paymentCommandService.refundIfEligible(userId, paymentId));

        assertThat(((ResponseStatusException) userRefund).getStatusCode().value())
                .isEqualTo(409);
        verify(paymentGateway, times(1)).issueRefund(any(), anyLong());
        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
        AtomicInteger refunds = new AtomicInteger();
        givenRefund(refunds::incrementAndGet);
        staleRefundClaims();
        given(paymentGateway.findRefundStatus("imp_1", sessionId(paymentId))).willReturn(actual);
        paymentReconciliationService.reconcileStaleRefundClaims();

        assertThat(refunds).hasValue(actual == PaymentGateway.RefundStatus.NOT_REFUNDED ? 1 : 0);
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(refundClaimStatus(paymentId)).isEqualTo("CONFIRMED");
        assertThat(subscription(userId)).isEqualTo(before);
        assertThat(receipts()).isZero();
    }

    @Test
    @DisplayName("다른 플랜 결제를 확정한 직후 앱이 죽어 환불을 부르지 못해도 대사가 환불한다")
    void otherPlanRefundSurvivesCrashAfterCommit() {
        Long userId = subscriber("other-plan-crash@example.com");
        Long paymentId = openCheckout(userId, premium);
        Map<String, Object> before = subscription(userId);
        givenRefund(() -> {});

        paymentCommandService.confirmSucceeded(paymentId, "imp_1", null, LocalDateTime.now()); // 확정 커밋까지만
        staleRefundClaims();
        given(paymentGateway.findRefundStatus("imp_1", sessionId(paymentId)))
                .willReturn(PaymentGateway.RefundStatus.NOT_REFUNDED);
        paymentReconciliationService.reconcileStaleRefundClaims();

        verify(paymentGateway, times(1)).issueRefund("imp_1", prorationAmount(paymentId));
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(subscription(userId)).isEqualTo(before);
    }

    // ===== 확정 요청이 서버에 오지 않은 차액 결제 =====

    @Test
    @DisplayName("차액을 낸 뒤 확정 요청이 오지 않아도 대사가 플랜을 한 번만 올린다")
    void lostProrationConfirm_isAppliedByReconciliation() {
        Long userId = subscriber("closed-tab@example.com");
        LocalDateTime before = endAt(userId);
        Long paymentId = abandonedProrationCheckout(userId);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, prorationAmount(paymentId));

        paymentReconciliationService.reconcilePendingPayments();
        paymentReconciliationService.reconcilePendingPayments();

        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
        assertThat(planCode(userId)).isEqualTo(premium);
        assertThat(endAt(userId)).isEqualTo(before);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class))
                .as("영수증 메일")
                .isEqualTo(1);
        verify(paymentGateway, never()).issueRefund(any(), anyLong());
    }

    @Test
    @DisplayName("확정 요청이 오지 않은 사이 구독이 끝났으면 대사가 차액을 전액 환불하고 구독은 그대로다")
    void lostProrationConfirmAfterSubscriptionEnded_isRefundedByReconciliation() {
        Long userId = subscriber("closed-tab-ended@example.com");
        Long paymentId = abandonedProrationCheckout(userId);
        expire(userId);
        Map<String, Object> before = subscription(userId);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, prorationAmount(paymentId));
        givenRefund(() -> {});

        paymentReconciliationService.reconcilePendingPayments();

        verify(paymentGateway).issueRefund("imp_1", prorationAmount(paymentId));
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(subscription(userId)).isEqualTo(before);
    }

    @Test
    @DisplayName("대사가 결제사에 묻는 동안 확정 요청이 먼저 끝나면 대사는 물러나고 플랜 변경과 영수증은 한 번뿐이다")
    void prorationConfirmedDuringReconciliation_isLeftAlone() {
        Long userId = subscriber("late-confirm@example.com");
        Long paymentId = abandonedProrationCheckout(userId);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, prorationAmount(paymentId));
        PaymentGateway.ReconcileResult paid = paymentGateway.findPaymentBySessionId("any");
        willAnswer(invocation -> {
                    completeProration(userId, paymentId, "imp_1");
                    return paid;
                })
                .given(paymentGateway)
                .findPaymentBySessionId(any());

        assertThat(prorationPaymentService.reconcilePending(paymentId)).isEqualTo(ReconcileOutcome.UNSETTLED);

        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
        assertThat(planCode(userId)).isEqualTo(premium);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class))
                .as("영수증 메일")
                .isEqualTo(1);
        verify(paymentGateway, never()).issueRefund(any(), anyLong());
    }

    @ParameterizedTest
    @CsvSource({
        "PAID, 1, PENDING",
        "READY, 0, PENDING",
        "UNKNOWN, 0, PENDING",
        "FAILED, 0, FAILED",
        "CANCELLED, 0, CANCELED"
    })
    @DisplayName("결제사에 정상 승인으로 남지 않은 차액 결제는 대사가 구독에 반영하지 않는다")
    void unpaidProration_isNotAppliedByReconciliation(
            PaymentGateway.ReconcileStatus gatewayStatus, long amountGap, String expectedStatus) {
        Long userId = subscriber("unpaid@example.com");
        Long paymentId = abandonedProrationCheckout(userId);
        Map<String, Object> before = subscription(userId);
        givenGatewayRecord(gatewayStatus, prorationAmount(paymentId) + amountGap);

        paymentReconciliationService.reconcilePendingPayments();

        assertThat(paymentStatus(paymentId)).isEqualTo(expectedStatus);
        assertThat(subscription(userId)).isEqualTo(before);
        verify(paymentGateway, never()).issueRefund(any(), anyLong());
    }

    // ===== 이미 처리된 차액 결제의 확정 요청 =====

    @Test
    @DisplayName("대사가 먼저 확정한 차액 결제에 확정 요청이 오면 성공 결과를 돌려주고 플랜 변경과 영수증은 한 번뿐이다")
    void confirmAfterReconciliation_returnsAppliedResult() {
        Long userId = subscriber("confirm-after-batch@example.com");
        Long paymentId = abandonedProrationCheckout(userId);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, prorationAmount(paymentId));
        paymentReconciliationService.reconcilePendingPayments();
        Map<String, Object> before = subscription(userId);

        Map<String, Object> response = completeProration(userId, paymentId, "imp_1");

        assertThat(response).containsEntry("success", true).containsEntry("paymentId", paymentId);
        assertThat(subscription(userId)).isEqualTo(before);
        assertThat(planCode(userId)).isEqualTo(premium);
        assertThat(receipts()).isEqualTo(1);
        verify(paymentGateway, never()).issueRefund(any(), anyLong());
    }

    @Test
    @DisplayName("같은 확정 요청을 다시 보내면 첫 응답과 같은 필드로 성공 결과를 돌려준다")
    void repeatedConfirm_returnsSameShape() {
        Long userId = subscriber("confirm-again@example.com");
        Long paymentId = prorationCheckout(userId);
        Map<String, Object> first = completeProration(userId, paymentId, "imp_1");

        Map<String, Object> replayed = completeProration(userId, paymentId, "imp_1");

        // 적용 시각은 DB 를 거치며 마이크로초로 잘리므로 뺀다
        assertThat(replayed)
                .usingRecursiveComparison()
                .ignoringFields("planChangeResult.effectiveDate")
                .isEqualTo(first);
        assertThat(replayed.get("planChangeResult").toString()).contains("effectiveDate");
        assertThat(receipts()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("이중 납부로 환불하는 결제는 다시 확정해도 환불 안내를 돌려주고 환불을 또 부르지 않는다")
    void repeatedConfirmOfUnappliedPayment_returnsRefundNotice(boolean refundSettled) {
        Long userId = subscriber("refund-again@example.com");
        Long first = prorationCheckout(userId, KEY_1);
        Long second = prorationCheckout(userId, KEY_2);
        completeProration(userId, first, "imp_1");
        givenRefund(() -> {
            if (!refundSettled) {
                throw new IllegalStateException("read timed out");
            }
        });
        completeProration(userId, second, "imp_2");
        assertThat(paymentStatus(second)).as("재현 전제").isEqualTo(refundSettled ? "REFUNDED" : "SUCCEEDED");
        Map<String, Object> before = subscription(userId);

        Map<String, Object> response = completeProration(userId, second, "imp_2");

        assertRefundNotice(response, second);
        assertThat(subscription(userId)).isEqualTo(before);
        assertThat(receipts()).isEqualTo(1);
        verify(paymentGateway, times(1)).issueRefund(any(), anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("재검증하는 동안 대사가 환불까지 끝내면 재검증 결과와 무관하게 환불 안내를 돌려주고 환불은 한 번뿐이다")
    void refundedByReconciliationDuringVerification_returnsRefundNotice(boolean verified) {
        Long userId = subscriber("refund-race@example.com");
        Long paymentId = abandonedProrationCheckout(userId);
        expire(userId);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, prorationAmount(paymentId));
        givenRefund(() -> {});
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willAnswer(invocation -> {
            paymentReconciliationService.reconcilePendingPayments();
            return verified; // 취소가 반영된 뒤에 조회했으면 false
        });

        Map<String, Object> response = prorationPaymentService.completeProrationPayment(userId, paymentId, "imp_1");

        assertRefundNotice(response, paymentId);
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(receipts()).isZero();
        verify(paymentGateway, times(1)).issueRefund(any(), anyLong());
    }

    @ParameterizedTest
    @EnumSource(
            value = PaymentStatus.class,
            names = {"FAILED", "CANCELED", "REFUNDED"})
    @DisplayName("승인되지 않은 채 실패·취소됐거나 사용자가 환불한 차액 결제의 확정 요청은 400 이다")
    void confirmOfClosedPayment_isRejected(PaymentStatus closedAs) {
        Long userId = subscriber("closed@example.com");
        Long paymentId = prorationCheckout(userId);
        if (closedAs == PaymentStatus.REFUNDED) {
            completeProration(userId, paymentId, "imp_1");
            givenRefund(() -> {});
            paymentCommandService.refundIfEligible(userId, paymentId);
            assertThat(paymentStatus(paymentId)).as("재현 전제").isEqualTo("REFUNDED");
        } else {
            jdbcTemplate.update("UPDATE payments SET status = ? WHERE id = ?", closedAs.name(), paymentId);
        }
        Map<String, Object> before = subscription(userId);
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willReturn(false); // 결제사에도 승인으로 남아 있지 않다

        Throwable thrown =
                catchThrowable(() -> prorationPaymentService.completeProrationPayment(userId, paymentId, "imp_1"));

        assertThat(thrown).isInstanceOf(ResponseStatusException.class);
        assertThat(((ResponseStatusException) thrown).getStatusCode().value()).isEqualTo(400);
        assertThat(paymentStatus(paymentId)).isEqualTo(closedAs.name());
        assertThat(subscription(userId)).isEqualTo(before);
    }

    @Test
    @DisplayName("차액 확정이 영수증 이벤트 저장에서 실패하면 응답 문구에 원인을 싣지 않고 확정과 플랜 변경을 되돌린다")
    void prorationConfirmFailure_hidesCauseAndRollsBack() {
        Long userId = subscriber("outbox-failure@example.com");
        Long paymentId = prorationCheckout(userId);
        beforeOutbox.set(() -> {
            throw new IllegalStateException("db down");
        });
        Throwable thrown;
        try {
            thrown = catchThrowable(() -> completeProration(userId, paymentId, "imp_1"));
        } finally {
            beforeOutbox.set(() -> {});
        }

        assertThat(thrown).isInstanceOf(ResponseStatusException.class).hasRootCauseMessage("db down");
        assertThat(((ResponseStatusException) thrown).getReason()).isEqualTo("아웃박스 이벤트 적재 실패");
        assertThat(paymentStatus(paymentId)).isEqualTo("PENDING");
        assertThat(planCode(userId)).isEqualTo(basic);
    }

    // ===== 닫힌 뒤에 승인된 차액 결제 =====

    @ParameterizedTest
    @CsvSource({"FAILED, true", "CANCELED, true", "FAILED, false", "CANCELED, false"})
    @DisplayName("실패·취소로 닫힌 차액이 뒤늦게 승인되면 확정 요청이든 paid 웹훅이든 플랜은 그대로 두고 한 번만 전액 환불한다")
    void lateApprovalOfClosedProration_isRefunded(PaymentStatus closedAs, boolean byClient) {
        Long userId = subscriber("late-approval@example.com");
        Long paymentId = prorationCheckout(userId);
        webhook(paymentId, closedAs);
        Map<String, Object> before = subscription(userId);
        List<String> claimAtRefundCall = new ArrayList<>();
        givenRefund(() -> claimAtRefundCall.add(refundClaimStatus(paymentId)));

        for (int i = 0; i < 2; i++) { // 두 번째는 재요청 또는 재전송이다
            if (byClient) {
                assertRefundNotice(completeProration(userId, paymentId, "imp_1"), paymentId);
            } else {
                paidWebhook(paymentId);
            }
        }

        assertThat(claimAtRefundCall).as("환불 호출 시점에 커밋돼 있는 시도 기록").containsExactly("CLAIMED");
        verify(paymentGateway).issueRefund("imp_1", prorationAmount(paymentId));
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(refundClaimStatus(paymentId)).isEqualTo("CONFIRMED");
        assertThat(subscription(userId)).isEqualTo(before);
        assertThat(receipts()).isZero();
        verify(paymentGateway, never()).hasBillingKey(any());
    }

    @Test
    @DisplayName("닫힌 차액의 확정 요청과 paid 웹훅이 동시에 와도 환불은 한 번뿐이다")
    void concurrentLateApprovals_refundOnce() throws Exception {
        Long userId = subscriber("late-approval-race@example.com");
        Long paymentId = prorationCheckout(userId);
        webhook(paymentId, PaymentStatus.CANCELED);
        Map<String, Object> before = subscription(userId);
        givenRefund(() -> {});
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willReturn(true);
        given(paymentGateway.verifyWebhookBasicValidation(any(), any())).willReturn(true);
        String paid = webhookBody(paymentId, "imp_1", "paid");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> running = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbcTemplate.queryForList("SELECT id FROM payments WHERE id = ? FOR UPDATE", paymentId);
                Future<?> client =
                        pool.submit(() -> prorationPaymentService.completeProrationPayment(userId, paymentId, "imp_1"));
                Future<?> webhook = pool.submit(() -> paymentCommandService.processWebhook(new HttpHeaders(), paid));
                awaitLockWaiters(2);
                return List.of(client, webhook);
            });
            for (Future<?> each : running) {
                each.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        verify(paymentGateway, times(1)).issueRefund(any(), anyLong());
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(subscription(userId)).isEqualTo(before);
    }

    @Test
    @DisplayName("닫힌 뒤 승인된 차액의 환불 결과를 모르면 대사가 이어받아 환불한다")
    void unsettledLateApprovalRefund_isFinishedByReconciliation() {
        Long userId = subscriber("late-approval-timeout@example.com");
        Long paymentId = prorationCheckout(userId);
        webhook(paymentId, PaymentStatus.CANCELED);
        givenRefund(() -> {
            throw new IllegalStateException("read timed out");
        });
        paidWebhook(paymentId);
        assertThat(paymentStatus(paymentId)).as("재현 전제").isEqualTo("SUCCEEDED");
        givenRefund(() -> {});
        staleRefundClaims();
        given(paymentGateway.findRefundStatus("imp_1", sessionId(paymentId)))
                .willReturn(PaymentGateway.RefundStatus.NOT_REFUNDED);

        paymentReconciliationService.reconcileStaleRefundClaims();

        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(refundClaimStatus(paymentId)).isEqualTo("CONFIRMED");
        assertThat(planCode(userId)).isEqualTo(basic);
    }

    @Test
    @DisplayName("아직 닫히지 않은 차액의 paid 웹훅은 아무것도 바꾸지 않는다")
    void paidWebhookOfPendingProration_changesNothing() {
        Long userId = subscriber("pending-proration-webhook@example.com");
        Long paymentId = prorationCheckout(userId);
        Map<String, Object> before = subscription(userId);

        paidWebhook(paymentId);

        assertThat(paymentStatus(paymentId)).isEqualTo("PENDING");
        assertThat(subscription(userId)).isEqualTo(before);
        verify(paymentGateway, never()).issueRefund(any(), anyLong());
    }

    @Test
    @DisplayName("이미 처리된 결제라도 남의 결제면 403, 없는 결제면 404 이다")
    void confirmOfOthersSettledPayment_isForbidden() {
        Long userId = subscriber("owner@example.com");
        Long otherId = subscriber("intruder@example.com");
        Long paymentId = prorationCheckout(userId);
        completeProration(userId, paymentId, "imp_1");

        assertThat(confirmStatus(otherId, paymentId)).isEqualTo(403);
        assertThat(confirmStatus(userId, paymentId + 1)).isEqualTo(404);
    }

    // ===== 실패·취소 웹훅 =====

    @Test
    @DisplayName("결제사 콘솔에서 확정된 차액을 취소하면 환불로 기록하고 올리기 전 플랜으로 되돌린다")
    void consoleCancelOfProration_revertsPlan() {
        Long userId = subscriber("console-cancel@example.com");
        LocalDateTime paidUntil = endAt(userId);
        Long paymentId = prorationCheckout(userId);
        completeProration(userId, paymentId, "imp_1");

        cancelInConsole(paymentId, "imp_1");
        cancelInConsole(paymentId, "imp_1"); // 재전송

        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(planCode(userId)).isEqualTo(basic);
        assertThat(subscription(userId).get("status")).isEqualTo("ACTIVE");
        assertThat(subscription(userId).get("auto_renew")).isEqualTo(true);
        assertThat(endAt(userId)).isEqualTo(paidUntil);
    }

    @Test
    @DisplayName("콘솔에서 차액을 취소해도 그 뒤에 낸 프리미엄 결제가 있으면 플랜을 유지하고, 그 결제까지 취소하면 되돌린다")
    void consoleCancelOfProration_keepsPlanWhileLaterPaymentRemains() {
        Long userId = subscriber("console-cancel-all@example.com");
        Long later = openCheckout(userId, premium);
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_2");
        confirmCheckout(ConfirmPath.CLIENT, userId, later);

        cancelInConsole(proration, "imp_2");
        assertThat(paymentStatus(proration)).isEqualTo("REFUNDED");
        assertThat(planCode(userId)).isEqualTo(premium);

        cancelInConsole(later, "imp_1");
        assertThat(paymentStatus(later)).isEqualTo("REFUNDED");
        assertThat(planCode(userId)).isEqualTo(basic);
        assertThat(subscription(userId).get("status")).isEqualTo("ACTIVE");
    }

    @ParameterizedTest
    @CsvSource({"FAILED, FAILED", "CANCELLED, CANCELED"})
    @DisplayName("24시간을 넘긴 차액이 결제사에서 실패·취소로 확인되면 대사가 결제만 닫는다")
    void expiredProrationClosedByGateway_isClosed(PaymentGateway.ReconcileStatus gatewayStatus, String expected) {
        Long userId = subscriber("expired-proration@example.com");
        Long paymentId = prorationCheckout(userId);
        createdMinutesAgo(paymentId, 25 * 60);
        Map<String, Object> before = subscription(userId);
        givenGatewayRecord(gatewayStatus, prorationAmount(paymentId));

        paymentReconciliationService.reconcilePendingPayments();

        assertThat(paymentStatus(paymentId)).isEqualTo(expected);
        assertThat(subscription(userId)).isEqualTo(before);
    }

    @ParameterizedTest
    @CsvSource({
        "FAILED, failed, FAILED, false",
        "CANCELLED, cancelled, CANCELED, false",
        "FAILED, failed, FAILED, true",
        "CANCELLED, cancelled, CANCELED, true"
    })
    @DisplayName("확정된 적 없는 결제의 실패·취소 웹훅은 그 결제만 닫고 다른 결제로 산 구독을 바꾸지 않는다")
    void failureWebhookOfUnconfirmedPayment_doesNotTouchSubscription(
            PaymentGateway.ReconcileStatus gatewayStatus, String webhookStatus, String expected, boolean proration) {
        Long userId = subscriber("other-webhook@example.com");
        Long paymentId = proration ? prorationCheckout(userId) : openCheckout(userId, basic);
        Map<String, Object> before = subscription(userId);
        givenGatewayRecord(gatewayStatus, prorationAmount(paymentId));

        gatewayWebhook(paymentId, "imp_1", webhookStatus);

        assertThat(paymentStatus(paymentId)).isEqualTo(expected);
        assertThat(subscription(userId)).isEqualTo(before);
    }

    @Test
    @DisplayName("확정된 결제에 실패 통지가 뒤늦게 반영돼도 결제와 플랜은 그대로다")
    void lateFailureWebhook_doesNotOverwriteConfirmedPayment() {
        Long userId = subscriber("late-failure@example.com");
        Long paymentId = prorationCheckout(userId);
        completeProration(userId, paymentId, "imp_1");

        webhook(paymentId, PaymentStatus.FAILED);

        assertThat(paymentStatus(paymentId)).isEqualTo("SUCCEEDED");
        assertThat(planCode(userId)).isEqualTo(premium);
    }

    @Test
    @DisplayName("다른 결제의 거래 번호가 적힌 취소 웹훅은 거절하고, 그 거래의 진짜 취소 웹훅은 그대로 처리한다")
    void webhookWithOtherTransaction_isRejected() {
        Long userId = subscriber("own-cancel@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        Long otherPayment = openCheckout(subscriber("other-cancel@example.com"), basic);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.CANCELLED, BASIC_PRICE, "imp_2");

        Throwable rejected = catchThrowable(() -> gatewayWebhook(otherPayment, "imp_1", "cancelled"));
        cancelInConsole(proration, "imp_1");

        assertThat(paymentStatus(proration)).isEqualTo("REFUNDED");
        assertThat(planCode(userId)).isEqualTo(basic);
        assertThat(rejected).isInstanceOf(ResponseStatusException.class);
        assertThat(((ResponseStatusException) rejected).getStatusCode().value()).isEqualTo(400);
        assertThat(paymentStatus(otherPayment)).isEqualTo("PENDING");
    }

    // ===== 결제 1건 환불 =====

    /** 환불이 확정되는 경로. 아임포트는 환불을 cancelled 웹훅(CANCELED)으로도 알린다. */
    enum RefundPath {
        API,
        REFUNDED_WEBHOOK,
        CANCELED_WEBHOOK
    }

    private void refund(RefundPath path, Long paymentId) {
        switch (path) {
            case API -> paymentCommandService.confirmRefunded(paymentId, BASIC_PRICE, LocalDateTime.now());
            case REFUNDED_WEBHOOK -> webhook(paymentId, PaymentStatus.REFUNDED);
            case CANCELED_WEBHOOK -> webhook(paymentId, PaymentStatus.CANCELED);
        }
    }

    @ParameterizedTest
    @EnumSource(RefundPath.class)
    @DisplayName("두 달을 결제하고 한 건을 환불하면 한 달만 줄고, 환불 통지가 경로마다 다시 와도 한 번만 줄어든다")
    void refundingOneOfTwoPayments_deductsOnlyItsPeriod(RefundPath first) {
        Long userId = subscriber("refund-one@example.com");
        LocalDateTime oneMonth = endAt(userId);
        checkoutPayment(userId, "SUCCEEDED");
        subscribe(userId, basic);
        Long second = checkoutPayment(userId, "SUCCEEDED");

        refund(first, second);
        for (RefundPath again : RefundPath.values()) {
            refund(again, second);
        }

        Map<String, Object> sub = subscription(userId);
        assertThat(paymentStatus(second)).isEqualTo("REFUNDED");
        assertThat(sub.get("status")).isEqualTo("ACTIVE");
        assertThat(sub.get("auto_renew")).isEqualTo(true);
        assertThat(sub.get("cancel_at_period_end")).isEqualTo(false);
        // 말일 보정(1/31 + 1개월 = 2/28) 때문에 더했다 뺀 날짜는 최대 3일 이르다
        assertThat(endAt(userId)).isBetween(oneMonth.minusDays(3), oneMonth);
        assertThat(sub.get("next_billing_at")).isEqualTo(sub.get("end_at"));
    }

    @ParameterizedTest
    @EnumSource(RefundPath.class)
    @DisplayName("남은 기간이 없는 환불은 구독을 즉시 해지한다")
    void refundingOnlyPayment_cancelsImmediately(RefundPath path) {
        Long userId = subscriber("refund-only@example.com");
        Long paymentId = checkoutPayment(userId, "SUCCEEDED");

        refund(path, paymentId);

        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(subscription(userId).get("status")).isEqualTo("CANCELED");
        assertThat(subscription(userId).get("auto_renew")).isEqualTo(false);
    }

    @ParameterizedTest
    @EnumSource(RefundPath.class)
    @DisplayName("재청구 결제를 환불하면 그 결제가 연장한 구독에서 그 기간만 줄어든다")
    void refundingRebill_deductsFromBilledSubscription(RefundPath path) {
        Long userId = expiredSubscriber("refund-rebill@example.com");
        recurringBillingService.runRecurringBilling();
        subscribe(userId, basic); // 재청구 한 달 + 직접 결제 한 달
        LocalDateTime twoMonths = endAt(userId);

        refund(path, rebillPayment(userId));

        assertThat(paymentStatus(rebillPayment(userId))).isEqualTo("REFUNDED");
        assertThat(subscription(userId).get("status")).isEqualTo("ACTIVE");
        assertThat(endAt(userId)).isEqualTo(twoMonths.minusMonths(1));
    }

    @Test
    @DisplayName("환불 확정과 환불 웹훅이 겹쳐도 기간은 한 번만 줄어든다")
    void concurrentRefundConfirmations_deductOnce() throws Exception {
        Long userId = subscriber("refund-race@example.com");
        subscribe(userId, basic);
        subscribe(userId, basic);
        LocalDateTime threeMonths = endAt(userId);
        Long paymentId = checkoutPayment(userId, "SUCCEEDED");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> running = new TransactionTemplate(transactionManager).execute(tx -> {
                // 먼저 온 확정을 결제 행을 바꾼 뒤 구독 행 앞에 세워 두고, 그 사이에 두 번째 통지를 보낸다
                jdbcTemplate.queryForList("SELECT id FROM subscriptions WHERE user_id = ? FOR UPDATE", userId);
                Future<?> confirm = pool.submit(() -> refund(RefundPath.API, paymentId));
                awaitLockWaiters(1);
                Future<?> webhook = pool.submit(() -> refund(RefundPath.REFUNDED_WEBHOOK, paymentId));
                awaitLockWaiters(2);
                return List.of(confirm, webhook);
            });
            for (Future<?> each : running) {
                each.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(endAt(userId)).isEqualTo(threeMonths.minusMonths(1));
    }

    @Test
    @DisplayName("차액 결제를 환불하면 기간은 그대로 두고 올리기 전 플랜으로 되돌린다")
    void refundingProration_revertsPlanOnly() {
        Long userId = subscriber("refund-proration@example.com");
        LocalDateTime before = endAt(userId);
        Long paymentId = prorationCheckout(userId);
        completeProration(userId, paymentId, "imp_1");
        assertThat(planCode(userId)).as("재현 전제").isEqualTo(premium);

        paymentCommandService.confirmRefunded(paymentId, prorationAmount(paymentId), LocalDateTime.now());
        paymentCommandService.confirmRefunded(paymentId, prorationAmount(paymentId), LocalDateTime.now());

        assertThat(planCode(userId)).isEqualTo(basic);
        assertThat(subscription(userId).get("status")).isEqualTo("ACTIVE");
        assertThat(subscription(userId).get("auto_renew")).isEqualTo(true);
        assertThat(endAt(userId)).isEqualTo(before);
    }

    @Test
    @DisplayName("프리미엄 요금으로 갱신된 달은 지난달 차액을 환불해도 프리미엄이다")
    void refundingProrationAfterRenewal_keepsPlan() {
        Long userId = subscriber("refund-after-renewal@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        expire(userId);
        recurringBillingService.runRecurringBilling();
        assertThat(paymentStatus(rebillPayment(userId))).as("재현 전제").isEqualTo("SUCCEEDED");

        refundByUser(userId, proration);

        assertThat(planCode(userId)).isEqualTo(premium);
    }

    @Test
    @DisplayName("다시 낸 차액으로 얻은 프리미엄은 예전 차액을 환불해도 남고, 그 차액까지 환불하면 베이직으로 돌아간다")
    void refundingOldProrationAfterSecondUpgrade_keepsPlan() {
        Long userId = subscriber("refund-old-upgrade@example.com");
        Long first = prorationCheckout(userId, KEY_1);
        completeProration(userId, first, "imp_1");
        scheduleDowngrade(userId);
        expire(userId);
        recurringBillingService.runRecurringBilling();
        assertThat(planCode(userId)).as("재현 전제").isEqualTo(basic);
        Long second = prorationCheckout(userId, KEY_2);
        completeProration(userId, second, "imp_2");

        refundByUser(userId, first);
        assertThat(planCode(userId)).isEqualTo(premium);

        refundByUser(userId, second);
        assertThat(planCode(userId)).isEqualTo(basic);
    }

    @Test
    @DisplayName("구독이 끝난 뒤 새로 산 프리미엄은 예전 차액을 환불해도 프리미엄이다")
    void refundingOldProrationAfterNewCheckout_keepsPlan() {
        Long userId = subscriber("refund-after-repurchase@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        membershipCommandService.cancel(userId, null);
        expire(userId);
        confirmCheckout(ConfirmPath.CLIENT, userId, openCheckout(userId, premium));
        assertThat(subscriptionRows(userId)).as("재현 전제: 새 구독").isEqualTo(2);

        refundByUser(userId, proration);

        assertThat(jdbcTemplate.queryForObject(
                        "SELECT p.code FROM subscriptions s JOIN plans p ON p.id = s.plan_id WHERE s.user_id = ?"
                                + " ORDER BY s.start_at DESC LIMIT 1",
                        String.class,
                        userId))
                .isEqualTo(premium);
    }

    @Test
    @DisplayName("프리미엄 요금의 재청구 결과를 아직 모르면 차액을 환불해도 플랜을 낮추지 않는다")
    void refundingProrationWhileRebillIsPending_keepsPlan() {
        Long userId = subscriber("refund-pending-rebill@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        pendingRebill(userId);

        refundByUser(userId, proration);

        assertThat(planCode(userId)).isEqualTo(premium);
    }

    @Test
    @DisplayName("차액보다 먼저 낸 결제나 먼저 시작한 재청구는 차액 환불로 플랜을 되돌리는 것을 막지 않는다")
    void paymentsBeforeProration_doNotKeepPlan() {
        Long userId = subscriber("refund-earlier-payments@example.com");
        checkoutPayment(userId, "SUCCEEDED");
        pendingRebill(userId);
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        assertThat(planCode(userId)).as("재현 전제").isEqualTo(premium);

        refundByUser(userId, proration);

        assertThat(planCode(userId)).isEqualTo(basic);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("구독에 반영하지 않고 환불하는 결제는 환불이 끝나기 전에도 세지 않아, 첫 차액을 환불하면 베이직으로 돌아간다")
    void unappliedPaymentAfterProration_doesNotKeepPlan(boolean duplicateProration) {
        Long userId = subscriber("refund-with-unapplied@example.com");
        Long first = prorationCheckout(userId, KEY_1);
        Long later = duplicateProration ? prorationCheckout(userId, KEY_2) : openCheckout(userId, basic);
        completeProration(userId, first, "imp_1");
        givenRefund(() -> {
            throw new IllegalStateException("read timed out");
        });
        if (duplicateProration) {
            completeProration(userId, later, "imp_2");
        } else {
            assertRefundConflict(catchThrowable(() -> confirmCheckout(ConfirmPath.CLIENT, userId, later)));
        }
        assertThat(paymentStatus(later)).as("재현 전제").isEqualTo("SUCCEEDED");

        refundByUser(userId, first);

        assertThat(planCode(userId)).isEqualTo(basic);
    }

    /** 사용자가 환불을 요청해 결제사가 접수했다 */
    private void refundByUser(Long userId, Long paymentId) {
        givenRefund(() -> {});
        paymentCommandService.refundIfEligible(userId, paymentId);
        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
    }

    /** 이용 기간이 남은 채 청구일이 와서 재청구했지만 결제사 응답을 받지 못했다 */
    private void pendingRebill(Long userId) {
        billingDue(userId);
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        assertThat(paymentStatus(rebillPayment(userId))).as("재현 전제").isEqualTo("PENDING");
    }

    @Test
    @DisplayName("관리자 보정은 다른 결제로 낸 기간이 남은 구독과 차액만 환불된 구독을 해지하지 않는다")
    void adminRepair_keepsSubscriptionStillPaidFor() {
        Long partlyRefunded = subscriber("admin-partial@example.com");
        checkoutPayment(partlyRefunded, "SUCCEEDED");
        subscribe(partlyRefunded, basic);
        refund(RefundPath.API, checkoutPayment(partlyRefunded, "SUCCEEDED"));
        Long prorationRefunded = subscriber("admin-proration@example.com");
        Long paymentId = prorationCheckout(prorationRefunded);
        completeProration(prorationRefunded, paymentId, "imp_1");
        paymentCommandService.confirmRefunded(paymentId, prorationAmount(paymentId), LocalDateTime.now());

        assertThat(adminSubscriptionService.cancelSubscriptionsForRefundedPayments())
                .isZero();

        assertThat(subscription(partlyRefunded).get("status")).isEqualTo("ACTIVE");
        assertThat(subscription(prorationRefunded).get("status")).isEqualTo("ACTIVE");
    }

    // ===== 다른 사용자의 해지 키와 환불 =====

    @Test
    @DisplayName("다른 사용자의 해지 키가 환불 키와 같은 문자열이어도 환불되고, 같은 환불을 다시 요청해도 한 번만 나간다")
    void othersCancelKeyDoesNotBlockRefund() {
        Long ownerId = subscriber("refund-owner@example.com");
        Long paymentId = checkoutPayment(ownerId, "SUCCEEDED");
        givenRefund(() -> {});
        membershipCommandService.cancel(
                subscriber("refund-other@example.com"), cancelRequest("payment.refund:" + paymentId));

        paymentCommandService.refundIfEligible(ownerId, paymentId);
        Throwable again = catchThrowable(() -> paymentCommandService.refundIfEligible(ownerId, paymentId));

        assertThat(paymentStatus(paymentId)).isEqualTo("REFUNDED");
        assertThat(refundClaimStatus(paymentId)).isEqualTo("CONFIRMED");
        assertThat(again).isInstanceOf(ResponseStatusException.class);
        verify(paymentGateway, times(1)).issueRefund("imp_1", BASIC_PRICE);
    }

    @Test
    @DisplayName("다른 사용자의 해지 키가 환불 키와 같은 문자열이어도 두 번 낸 차액은 환불된다")
    void othersCancelKeyDoesNotBlockDuplicateProrationRefund() {
        Long ownerId = subscriber("duplicate-owner@example.com");
        Long first = prorationCheckout(ownerId, KEY_1);
        Long second = prorationCheckout(ownerId, KEY_2);
        completeProration(ownerId, first, "imp_1");
        givenRefund(() -> {});
        membershipCommandService.cancel(
                subscriber("duplicate-other@example.com"), cancelRequest("payment.refund:" + second));

        completeProration(ownerId, second, "imp_2");

        assertThat(paymentStatus(second)).isEqualTo("REFUNDED");
    }

    @Test
    @DisplayName("두 사용자가 같은 해지 키를 보내도 각자의 구독이 해지 예약된다")
    void sameCancelKeyOfTwoUsers_cancelsBoth() {
        Long first = subscriber("same-key-1@example.com");
        Long second = subscriber("same-key-2@example.com");

        membershipCommandService.cancel(first, cancelRequest(KEY_1));
        membershipCommandService.cancel(second, cancelRequest(KEY_1));

        assertThat(subscription(first).get("cancel_at_period_end")).isEqualTo(true);
        assertThat(subscription(second).get("cancel_at_period_end")).isEqualTo(true);
    }

    @Test
    @DisplayName("해지 키는 150자까지 받고, 넘으면 400 이며 구독을 바꾸지 않는다")
    void cancelKeyLengthIsLimited() {
        Long userId = subscriber("long-key@example.com");
        Map<String, Object> before = subscription(userId);

        Throwable tooLong =
                catchThrowable(() -> membershipCommandService.cancel(userId, cancelRequest("k".repeat(151))));

        assertThat(tooLong).isInstanceOf(ResponseStatusException.class);
        assertThat(((ResponseStatusException) tooLong).getStatusCode().value()).isEqualTo(400);
        assertThat(subscription(userId)).isEqualTo(before);

        membershipCommandService.cancel(userId, cancelRequest("k".repeat(150)));
        assertThat(subscription(userId).get("cancel_at_period_end")).isEqualTo(true);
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

    // ===== 갱신 청구를 기다리는 유예 시간 =====

    @Test
    @DisplayName("자동갱신 구독은 종료 시각이 지나도 24시간 동안 이용 자격과 플랜이 유지된다")
    void renewingSubscriptionKeepsAccessForGracePeriod() {
        Long userId = subscriber("grace@example.com", premium);
        endedMinutesAgo(userId, 24 * 60 - 5);

        assertThat(membershipEligibilityService.isMember(userId)).isTrue();
        assertThat(membershipEligibilityService.concurrentStreams(userId)).isEqualTo(4);
        assertThat(membershipReadService.getMyMembership(userId).status).isEqualTo(MembershipSubscriptionStatus.ACTIVE);

        endedMinutesAgo(userId, 24 * 60 + 5);

        assertThat(membershipEligibilityService.isMember(userId)).isFalse();
        assertThat(membershipReadService.getMyMembership(userId).status)
                .isEqualTo(MembershipSubscriptionStatus.EXPIRED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cancel_at_period_end = true, auto_renew = false", "status = 'PAST_DUE'"})
    @DisplayName("해지를 예약했거나 결제가 거절된 구독에는 유예 시간이 없다")
    void endedSubscriptionHasNoGracePeriod(String state) {
        Long userId = subscriber("no-grace@example.com");
        endedMinutesAgo(userId, 5);
        jdbcTemplate.update("UPDATE subscriptions SET " + state + " WHERE user_id = ?", userId);

        assertThat(membershipEligibilityService.isMember(userId)).isFalse();
        assertThat(membershipReadService.getMyMembership(userId).status)
                .isNotEqualTo(MembershipSubscriptionStatus.ACTIVE);
    }

    @ParameterizedTest
    @ValueSource(ints = {5, 25 * 60})
    @DisplayName("종료 시각이 지난 자동갱신 구독을 해지하면 해지 예약이 남고 다음 배치가 청구하지 않는다")
    void cancelAfterPeriodEnd_stopsCharge(int minutesAfterEnd) {
        Long userId = subscriber("grace-cancel@example.com");
        endedMinutesAgo(userId, minutesAfterEnd);

        membershipCommandService.cancel(userId, null);
        recurringBillingService.runRecurringBilling();

        assertThat(charges.get()).isZero();
        assertThat(subscription(userId).get("auto_renew")).isEqualTo(false);
        assertThat(subscription(userId).get("cancel_at_period_end")).isEqualTo(true);
        assertThat(membershipEligibilityService.isMember(userId)).isFalse();
    }

    @Test
    @DisplayName("청구가 나간 뒤 해지하면 낸 한 달은 이용하고 그다음부터 청구하지 않는다")
    void cancelDuringCharge_keepsPaidMonth() {
        Long userId = expiredSubscriber("cancel-during-charge@example.com");
        endedMinutesAgo(userId, 5);
        givenCharge(() -> membershipCommandService.cancel(userId, null));

        recurringBillingService.runRecurringBilling();

        assertRenewedExactlyOnce(userId);
        assertThat(membershipEligibilityService.isMember(userId)).isTrue();
        assertThat(subscription(userId).get("cancel_at_period_end")).isEqualTo(true);
        endedMinutesAgo(userId, 5);
        recurringBillingService.runRecurringBilling();
        assertThat(charges.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("결과를 모르는 청구가 있을 때 해지하면, 승인된 청구는 한 달로 반영되고 나가지 않은 청구는 다시 하지 않는다")
    void cancelWhileChargeIsUnknown(boolean approved) {
        Long userId = subscriber("cancel-unknown@example.com");
        endedMinutesAgo(userId, 5);
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        Long rebill = rebillPayment(userId);

        membershipCommandService.cancel(userId, null);
        if (approved) {
            givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, BASIC_PRICE);
        } else {
            givenNoGatewayRecord();
        }
        createdMinutesAgo(rebill, 6);
        paymentReconciliationService.reconcilePendingPayments();
        recurringBillingService.runRecurringBilling();

        assertThat(charges.get()).isEqualTo(1);
        assertThat(membershipEligibilityService.isMember(userId)).isEqualTo(approved);
        assertThat(subscription(userId).get("cancel_at_period_end")).isEqualTo(true);
        if (approved) {
            assertRenewedExactlyOnce(userId);
        }
    }

    @Test
    @DisplayName("유예 중에는 새 결제창을 열지 않는다 - 배치의 청구와 겹쳐 두 번 낼 수 있다")
    void checkoutDuringGracePeriod_isRejected() {
        Long userId = subscriber("grace-checkout@example.com");
        endedMinutesAgo(userId, 5);
        PaymentCheckoutCreateRequestDto request = new PaymentCheckoutCreateRequestDto();
        request.planCode = basic;
        request.idempotencyKey = KEY_1;

        assertThat(catchThrowable(() -> paymentCommandService.checkout(userId, request)))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("미리 연 결제창을 유예 중에 결제하면 지금부터 한 달이 되고, 나가지 않은 청구를 정리해도 다시 청구하지 않는다")
    void paymentDuringGracePeriod_isNotChargedAgain(boolean samePlan) {
        Long userId = subscriber("grace-pay@example.com");
        endedMinutesAgo(userId, 5);
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        Long rebill = rebillPayment(userId);

        confirmCheckout(ConfirmPath.CLIENT, userId, openCheckout(userId, samePlan ? basic : premium));
        createdMinutesAgo(rebill, 6);
        givenNoGatewayRecord();
        paymentReconciliationService.reconcilePendingPayments();
        recurringBillingService.runRecurringBilling();

        assertThat(charges.get()).as("결제 전에 나간 청구 한 번뿐").isEqualTo(1);
        assertThat(subscriptionRows(userId)).isEqualTo(1);
        assertThat(planCode(userId)).isEqualTo(samePlan ? basic : premium);
        assertThat(endAt(userId)).isCloseTo(LocalDateTime.now().plusMonths(1), within(1, ChronoUnit.MINUTES));
    }

    // ===== 자동 청구와 직접 결제가 겹친 경우 =====

    /** 나간 재청구가 승인으로 확인되는 경로 */
    enum RebillApproval {
        RESPONSE,
        WEBHOOK,
        RECONCILIATION
    }

    /** 재청구가 나가고 그 결과를 알기 전에 beforeApproval 이 일어난 뒤, path 로 승인이 확인된다. */
    private void approveRebill(RebillApproval path, Long userId, Runnable beforeApproval) {
        if (path == RebillApproval.RESPONSE) {
            givenCharge(beforeApproval);
            recurringBillingService.runRecurringBilling();
            return;
        }
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        beforeApproval.run();
        approveUnknownRebill(path, userId);
    }

    private void approveUnknownRebill(RebillApproval path, Long userId) {
        Long rebill = rebillPayment(userId);
        if (path == RebillApproval.WEBHOOK) {
            paidWebhook(rebill);
        } else {
            givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, BASIC_PRICE);
            createdMinutesAgo(rebill, 6);
            paymentReconciliationService.reconcilePendingPayments();
        }
    }

    @ParameterizedTest
    @EnumSource(RebillApproval.class)
    @DisplayName("자동 청구가 승인되면 어느 경로로 확정되든 영수증 이벤트가 한 번만 남고, 다른 메일은 보내지 않는다")
    void rebillApproved_leavesOneReceipt(RebillApproval path) throws Exception {
        Long userId = subscriber("rebill-receipt@example.com");
        endedMinutesAgo(userId, 5);

        approveRebill(path, userId, () -> {});
        Long rebill = rebillPayment(userId);
        webhook(rebill, PaymentStatus.SUCCEEDED); // 다른 경로의 승인 통지가 또 온다
        createdMinutesAgo(rebill, 6);
        paymentReconciliationService.reconcilePendingPayments();
        recurringBillingService.runRecurringBilling();

        assertThat(receipts()).isEqualTo(1);
        Map<String, Object> outbox = jdbcTemplate.queryForMap("SELECT topic, payload FROM outbox_events");
        assertThat(outbox.get("topic")).isEqualTo("payment.succeeded");
        PaymentSucceededEventDto event = new ObjectMapper()
                .findAndRegisterModules()
                .readValue((String) outbox.get("payload"), PaymentSucceededEventDto.class);
        assertThat(event.getEventId()).isNotBlank();
        assertThat(event.getPaymentId()).isEqualTo(rebill);
        assertThat(event.getUserId()).isEqualTo(userId);
        assertThat(event.getPlanCode()).isEqualTo(basic);
        assertThat(event.getAmount()).isEqualTo(BASIC_PRICE);
        assertThat(event.getPaidAt()).isNotNull();
        verifyNoInteractions(notificationService);
    }

    @Test
    @DisplayName("영수증 이벤트를 남기지 못하면 재청구 확정도 되돌아가고, 대사가 확정과 이벤트를 함께 마무리한다")
    void receiptFailure_rollsBackRebill() {
        Long userId = subscriber("rebill-receipt-fail@example.com");
        endedMinutesAgo(userId, 5);
        LocalDateTime ended = endAt(userId);
        beforeOutbox.set(() -> {
            throw new IllegalStateException("이벤트 저장 실패");
        });
        try {
            recurringBillingService.runRecurringBilling();
        } finally {
            beforeOutbox.set(() -> {});
        }
        assertThat(paymentStatus(rebillPayment(userId))).isEqualTo("PENDING");
        assertThat(endAt(userId)).isEqualTo(ended);

        approveUnknownRebill(RebillApproval.RECONCILIATION, userId);

        assertRenewedExactlyOnce(userId, ended);
        assertThat(receipts()).isEqualTo(1);
    }

    /** 앞에서 환불을 부르지 못한 시도가 있으면 대사가 마무리한다 */
    private void settleRefundClaims() {
        staleRefundClaims();
        given(paymentGateway.findRefundStatus(any(), any())).willReturn(PaymentGateway.RefundStatus.NOT_REFUNDED);
        paymentReconciliationService.reconcileStaleRefundClaims();
    }

    /** 한 번만 내고 끝났다: 환불은 refunded 한 건뿐이고, 이용할 수 있는 구독 하나가 지금부터 한 달이다. */
    private void assertPaidOnce(Long userId, Long refunded, Long kept, AtomicInteger refunds) {
        assertThat(refunds).as("환불 호출 수").hasValue(1);
        assertThat(paymentStatus(refunded)).as("늦게 확정된 결제").isEqualTo("REFUNDED");
        assertThat(paymentStatus(kept)).as("먼저 확정된 결제").isEqualTo("SUCCEEDED");
        assertThat(usableSubscriptions(userId)).as("이용할 수 있는 구독 수").isEqualTo(1);
        assertThat(endAt(userId)).isCloseTo(LocalDateTime.now().plusMonths(1), within(1, ChronoUnit.MINUTES));
    }

    private int usableSubscriptions(Long userId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM subscriptions WHERE user_id = ? AND status = 'ACTIVE' AND end_at > ?",
                Integer.class,
                userId,
                LocalDateTime.now());
    }

    @ParameterizedTest
    @EnumSource(RebillApproval.class)
    @DisplayName("연체 재시도의 결과를 모르는 사이 해지하고 새로 결제했으면, 늦게 승인된 재시도는 옛 구독을 되살리지 않고 한 번만 전액 환불된다")
    void rebillApprovedAfterResubscribe_isRefunded(RebillApproval path) {
        Long userId = subscriber("resubscribed@example.com");
        pastDue(userId);
        jdbcTemplate.update(
                "UPDATE subscriptions SET next_billing_at = ? WHERE user_id = ?",
                LocalDateTime.now().minusMinutes(1),
                userId);
        AtomicInteger refunds = new AtomicInteger();
        givenRefund(refunds::incrementAndGet);
        AtomicReference<Long> checkout = new AtomicReference<>();

        approveRebill(path, userId, () -> {
            membershipCommandService.cancel(userId, null);
            checkout.set(openCheckout(userId, basic));
            confirmCheckout(ConfirmPath.CLIENT, userId, checkout.get());
        });
        settleRefundClaims();
        webhook(rebillPayment(userId), PaymentStatus.SUCCEEDED); // 다른 경로의 승인 통지가 또 온다
        settleRefundClaims();

        assertPaidOnce(userId, rebillPayment(userId), checkout.get(), refunds);
        assertThat(receiptPayments()).as("영수증이 나가는 결제").containsExactly(checkout.get());
        assertThat(jdbcTemplate.queryForList(
                        "SELECT status FROM subscriptions WHERE user_id = ? ORDER BY id", String.class, userId))
                .containsExactly("CANCELED", "ACTIVE");
    }

    @ParameterizedTest
    @CsvSource({
        "RESPONSE,true",
        "RESPONSE,false",
        "WEBHOOK,true",
        "WEBHOOK,false",
        "RECONCILIATION,true",
        "RECONCILIATION,false"
    })
    @DisplayName("재청구의 결과를 모르는 사이 직접 결제해 같은 구독이 갱신됐으면, 늦게 승인된 재청구는 한 번만 전액 환불되고 구독은 그대로다")
    void rebillApprovedAfterRepay_isRefunded(RebillApproval path, boolean samePlan) {
        Long userId = expiredSubscriber("repaid@example.com");
        AtomicInteger refunds = new AtomicInteger();
        givenRefund(refunds::incrementAndGet);
        AtomicReference<Long> checkout = new AtomicReference<>();

        approveRebill(path, userId, () -> {
            checkout.set(openCheckout(userId, samePlan ? basic : premium));
            confirmCheckout(ConfirmPath.CLIENT, userId, checkout.get());
        });
        settleRefundClaims();
        webhook(rebillPayment(userId), PaymentStatus.SUCCEEDED);
        settleRefundClaims();

        assertPaidOnce(userId, rebillPayment(userId), checkout.get(), refunds);
        assertThat(receiptPayments()).as("영수증이 나가는 결제").containsExactly(checkout.get());
        assertThat(subscriptionRows(userId)).isEqualTo(1);
        assertThat(planCode(userId)).isEqualTo(samePlan ? basic : premium);
    }

    @ParameterizedTest
    @EnumSource(ConfirmPath.class)
    @DisplayName("결제창이 열린 사이 재청구가 승인됐으면, 그 결제창으로 낸 돈은 한 번만 전액 환불되고 구독은 그대로다")
    void checkoutPaidAfterRebillApproved_isRefunded(ConfirmPath path) {
        Long userId = expiredSubscriber("checkout-late@example.com");
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        Long checkout = openCheckout(userId, basic);
        approveUnknownRebill(RebillApproval.RECONCILIATION, userId);
        assertRenewedExactlyOnce(userId);
        AtomicInteger refunds = new AtomicInteger();
        givenRefund(refunds::incrementAndGet);

        Throwable first = catchThrowable(() -> confirmCheckout(path, userId, checkout));
        Throwable second = catchThrowable(() -> confirmCheckout(path, userId, checkout));

        assertPaidOnce(userId, checkout, rebillPayment(userId), refunds);
        assertThat(receiptPayments()).as("영수증이 나가는 결제").containsExactly(rebillPayment(userId));
        if (path == ConfirmPath.CLIENT) {
            assertRefundConflict(first);
            assertRefundConflict(second);
        } else {
            assertThat(first).isNull();
            assertThat(second).isNull();
        }
    }

    @Test
    @DisplayName("지난달 재청구로 낸 기간이 끝난 뒤 연 결제창 두 개를 모두 결제하면 환불하지 않고 두 달이 된다")
    void endedRebillPeriod_doesNotRefundCheckout() {
        Long userId = expiredSubscriber("last-month@example.com");
        recurringBillingService.runRecurringBilling();
        jdbcTemplate.update(
                "UPDATE payments SET paid_at = ? WHERE user_id = ?",
                LocalDateTime.now().minusMonths(1).minusDays(2),
                userId);
        expire(userId);
        Long first = openCheckout(userId, basic);
        Long second = openCheckout(userId, basic);

        confirmCheckout(ConfirmPath.CLIENT, userId, first);
        confirmCheckout(ConfirmPath.CLIENT, userId, second);

        verify(paymentGateway, never()).issueRefund(any(), anyLong());
        assertThat(endAt(userId)).isCloseTo(LocalDateTime.now().plusMonths(2), within(1, ChronoUnit.MINUTES));
    }

    @Test
    @DisplayName("지난달 청구가 유예 중에 늦게 승인됐어도, 그 기간이 끝난 직후 연 결제창 두 개를 모두 결제하면 환불하지 않고 두 달이 된다")
    void endedLateRebillPeriod_doesNotRefundCheckout() {
        Long userId = expiredSubscriber("late-last-month@example.com");
        recurringBillingService.runRecurringBilling();
        endedMinutesAgo(userId, 5);
        jdbcTemplate.update(
                "UPDATE payments SET paid_at = ? WHERE user_id = ?",
                LocalDateTime.now().minusMonths(1).plusMinutes(15), // 앞선 종료 시각에서 20분 뒤
                userId);
        Long first = openCheckout(userId, basic);
        Long second = openCheckout(userId, basic);

        confirmCheckout(ConfirmPath.CLIENT, userId, first);
        confirmCheckout(ConfirmPath.CLIENT, userId, second);

        verify(paymentGateway, never()).issueRefund(any(), anyLong());
        assertThat(endAt(userId)).isCloseTo(LocalDateTime.now().plusMonths(2), within(1, ChronoUnit.MINUTES));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("재청구 승인과 새 결제의 확정이 동시에 와도 하나만 구독에 반영되고 나머지는 한 번만 환불된다")
    void concurrentRebillAndCheckoutConfirms_applyOnlyOne(boolean canceled) throws Exception {
        Long userId = subscriber("rebill-race@example.com");
        pastDue(userId);
        billingDue(userId);
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        Long rebill = rebillPayment(userId);
        if (canceled) {
            membershipCommandService.cancel(userId, null);
        }
        Long checkout = openCheckout(userId, basic);
        AtomicInteger refunds = new AtomicInteger();
        givenRefund(refunds::incrementAndGet);
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willReturn(true);
        givenGatewayRecord(PaymentGateway.ReconcileStatus.PAID, BASIC_PRICE);

        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<Throwable>> confirms = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbcTemplate.queryForList("SELECT id FROM users WHERE id = ? FOR UPDATE", userId);
                List<Future<Throwable>> started = new ArrayList<>();
                for (Runnable confirm : List.<Runnable>of(
                        () -> webhook(rebill, PaymentStatus.SUCCEEDED),
                        () -> paymentCommandService.reconcilePending(rebill),
                        () -> paymentCommandService.completePayment(userId, checkout, "imp_1"),
                        () -> webhook(checkout, PaymentStatus.SUCCEEDED))) {
                    started.add(pool.submit(() -> catchThrowable(confirm::run)));
                }
                awaitLockWaiters(4);
                return started;
            });
            for (Future<Throwable> confirm : confirms) {
                Throwable thrown = confirm.get(20, TimeUnit.SECONDS);
                if (thrown != null) { // 새 결제가 환불되는 쪽이면 확정 요청만 안내를 받는다
                    assertRefundConflict(thrown);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        settleRefundClaims();

        boolean rebillApplied = paymentStatus(rebill).equals("SUCCEEDED");
        assertPaidOnce(userId, rebillApplied ? checkout : rebill, rebillApplied ? rebill : checkout, refunds);
    }

    // ===== 결제사에 닿지 않은 재청구 =====

    @ParameterizedTest
    @ValueSource(ints = {30, 25 * 60})
    @DisplayName("청구 요청이 결제사에 닿지 않았으면 결제사가 돌아온 뒤 대사와 배치 한 번으로 갱신되고 그동안 이용이 끊기지 않는다")
    void outageAtRenewal_recoversOnNextSweep(int outageMinutes) {
        Long userId = subscriber("outage-renewal@example.com");
        endedMinutesAgo(userId, 5);
        LocalDateTime ended = endAt(userId);
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        assertThat(membershipEligibilityService.isMember(userId))
                .as("장애 중 이용 자격")
                .isTrue();

        givenCharge(() -> {});
        givenNoGatewayRecord();
        createdMinutesAgo(rebillPayment(userId), outageMinutes);
        paymentReconciliationService.reconcilePendingPayments();
        recurringBillingService.runRecurringBilling();

        assertThat(charges.get()).as("장애 때 한 번, 복구 뒤 한 번").isEqualTo(2);
        assertRenewedExactlyOnce(userId, ended);
        assertThat(subscription(userId).get("retry_count")).isEqualTo(0);
    }

    @Test
    @DisplayName("연체 재시도가 결제사에 닿지 않았으면 3일 뒤가 아니라 다음 배치가 같은 시도로 다시 청구한다")
    void outageAtRetry_recoversOnNextSweep() {
        Long userId = expiredSubscriber("outage-retry@example.com");
        Long subscriptionId = (Long) subscription(userId).get("id");
        recurringBillingService.finishCharge(
                subscriptionId,
                RecurringBillingService.ChargeOutcome.declined("CARD_DECLINED", "카드 거절"),
                LocalDateTime.now());
        givenChargeTimesOut();
        recurringBillingService.retryBilling(subscriptionId, 1);
        String firstOrder = sessionId(rebillPayment(userId));

        givenCharge(() -> {});
        givenNoGatewayRecord();
        createdMinutesAgo(rebillPayment(userId), 6);
        paymentReconciliationService.reconcilePendingPayments();
        recurringBillingService.runRecurringBilling();

        assertThat(sessionId(rebillPayment(userId))).isEqualTo(firstOrder);
        assertRenewedExactlyOnce(userId);
    }

    // ===== 차액 환불과 자동 청구가 겹칠 때 =====

    @Test
    @DisplayName("자동 청구가 시작된 뒤 기록을 남기기 전에 차액이 환불되면 되돌린 플랜의 요금으로 청구한다")
    void prorationRefundedBeforeChargeIsRecorded_chargesRevertedPlan() {
        Long userId = subscriber("refund-before-record@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        billingDue(userId);

        sweepWith(() -> refundByUser(userId, proration));

        assertThat(planCode(userId)).isEqualTo(basic);
        assertThat(prorationAmount(rebillPayment(userId))).isEqualTo(BASIC_PRICE);
        assertThat(paymentStatus(rebillPayment(userId))).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("종료 시각이 지나 갱신을 기다리는 동안 차액을 환불하면 되돌린 플랜의 요금으로 청구한다")
    void prorationRefundedWhileAwaitingRenewal_chargesRevertedPlan() {
        Long userId = subscriber("refund-in-grace@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        endedMinutesAgo(userId, 5);
        LocalDateTime ended = endAt(userId);

        refundByUser(userId, proration);
        assertThat(planCode(userId)).isEqualTo(basic);

        recurringBillingService.runRecurringBilling();
        assertThat(prorationAmount(rebillPayment(userId))).isEqualTo(BASIC_PRICE);
        assertRenewedExactlyOnce(userId, ended);
    }

    @Test
    @DisplayName("갱신 청구가 거절돼 연체된 구독의 차액을 환불하면 되돌린 플랜의 요금으로 다시 청구한다")
    void prorationRefundedWhilePastDue_retriesWithRevertedPlan() {
        Long userId = subscriber("refund-past-due@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        pastDue(userId);
        assertThat(prorationAmount(rebillPayment(userId))).as("거절된 청구").isEqualTo(PREMIUM_PRICE);

        refundByUser(userId, proration);
        assertThat(planCode(userId)).isEqualTo(basic);
        assertThat(subscription(userId).get("status")).isEqualTo("PAST_DUE");

        givenCharge(() -> {});
        recurringBillingService.retryBilling((Long) subscription(userId).get("id"), 1);
        assertThat(prorationAmount(rebillPayment(userId))).isEqualTo(BASIC_PRICE);
        assertRenewedExactlyOnce(userId);
    }

    @Test
    @DisplayName("연체 뒤 다시 시작한 청구의 결과를 모르면 차액을 환불해도 플랜을 유지한다")
    void prorationRefundedAfterRetryStarted_keepsPlan() {
        Long userId = subscriber("refund-past-due-pending@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        pastDue(userId);
        givenChargeTimesOut();
        recurringBillingService.retryBilling((Long) subscription(userId).get("id"), 1);
        assertThat(paymentStatus(rebillPayment(userId))).as("재현 전제").isEqualTo("PENDING");

        refundByUser(userId, proration);

        assertThat(planCode(userId)).isEqualTo(premium);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("기간을 준 체크아웃 결제의 환불은 갱신을 기다리거나 연체된 구독을 바꾸지 않는다")
    void checkoutRefundedAfterPeriodEnd_doesNotTouchSubscription(boolean declined) {
        Long userId = subscriber("refund-checkout-ended@example.com");
        Long checkout = checkoutPayment(userId, "SUCCEEDED");
        if (declined) {
            pastDue(userId);
        } else {
            endedMinutesAgo(userId, 5);
        }
        Map<String, Object> before = subscription(userId);

        refund(RefundPath.CANCELED_WEBHOOK, checkout);

        assertThat(paymentStatus(checkout)).isEqualTo("REFUNDED");
        assertThat(subscription(userId)).isEqualTo(before);
    }

    @Test
    @DisplayName("갱신을 기다리는 동안 이미 시작한 재청구의 결과를 모르면 차액을 환불해도 플랜을 유지한다")
    void prorationRefundedAfterRenewalStarted_keepsPlan() {
        Long userId = subscriber("refund-in-grace-pending@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        endedMinutesAgo(userId, 5);
        givenChargeTimesOut();
        recurringBillingService.runRecurringBilling();
        assertThat(paymentStatus(rebillPayment(userId))).as("재현 전제").isEqualTo("PENDING");

        refundByUser(userId, proration);

        assertThat(planCode(userId)).isEqualTo(premium);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("차액 환불이 커밋되기 전이면 자동 청구는 환불이 끝나기를 기다린 뒤 되돌린 플랜의 요금으로 청구한다")
    void chargeWaitsForProrationRefundInProgress(boolean periodEnded) throws Exception {
        Long userId = subscriber("refund-in-progress@example.com");
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        if (periodEnded) {
            endedMinutesAgo(userId, 5);
        } else {
            billingDue(userId);
        }
        ExecutorService pool = Executors.newSingleThreadExecutor();
        CountDownLatch refundApplied = new CountDownLatch(1);
        AtomicReference<Future<?>> refund = new AtomicReference<>();
        try {
            sweepWith(() -> {
                refund.set(pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                    paymentCommandService.confirmRefunded(proration, prorationAmount(proration), LocalDateTime.now());
                    refundApplied.countDown();
                    awaitLockWaiters(1);
                })));
                await(refundApplied);
            });
            refund.get().get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(planCode(userId)).isEqualTo(basic);
        assertThat(prorationAmount(rebillPayment(userId))).isEqualTo(BASIC_PRICE);
    }

    @Test
    @DisplayName("자동 청구가 시작된 뒤 기록을 남기기 전에 해지하면 청구하지 않는다")
    void cancelBeforeChargeIsRecorded_stopsCharge() {
        Long userId = subscriber("cancel-before-record@example.com");
        billingDue(userId);

        sweepWith(() -> membershipCommandService.cancel(userId, null));

        assertThat(charges.get()).isZero();
        assertThat(rebillPayment(userId)).isNull();
        assertThat(subscription(userId).get("cancel_at_period_end")).isEqualTo(true);
    }

    @Test
    @DisplayName("자동 청구가 시작된 뒤 기록을 남기기 전에 직접 결제하면 그 기간을 또 청구하지 않는다")
    void repayBeforeChargeIsRecorded_stopsCharge() {
        Long userId = expiredSubscriber("repay-before-record@example.com");

        sweepWith(() -> subscribe(userId, basic));

        assertThat(charges.get()).isZero();
        assertThat(endAt(userId)).isCloseTo(LocalDateTime.now().plusMonths(1), within(1, ChronoUnit.MINUTES));
    }

    @Test
    @DisplayName("차액보다 먼저 시작한 베이직 재청구는 차액 뒤에 승인돼도, 차액을 환불하면 베이직으로 되돌린다")
    void rebillStartedBeforeProration_doesNotKeepPlan() {
        Long userId = subscriber("refund-earlier-rebill@example.com");
        pendingRebill(userId);
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        webhook(rebillPayment(userId), PaymentStatus.SUCCEEDED);
        assertThat(paymentStatus(rebillPayment(userId))).as("재현 전제").isEqualTo("SUCCEEDED");

        refundByUser(userId, proration);

        assertThat(planCode(userId)).isEqualTo(basic);
    }

    @Test
    @DisplayName("플랜을 유지한 채 차액을 환불한 뒤, 근거가 된 결제까지 모두 환불하면 남은 기간은 베이직이다")
    void refundingLastPaymentAfterProration_revertsPlan() {
        Long userId = subscriber("refund-everything@example.com");
        LocalDateTime paidUntil = endAt(userId);
        Long first = openCheckout(userId, premium); // 차액을 내기 전에 연 결제창 두 개
        Long second = openCheckout(userId, premium);
        Long proration = prorationCheckout(userId);
        completeProration(userId, proration, "imp_1");
        confirmCheckout(ConfirmPath.CLIENT, userId, first);
        confirmCheckout(ConfirmPath.CLIENT, userId, second);
        refundByUser(userId, proration);

        refundByUser(userId, first);
        assertThat(planCode(userId)).as("프리미엄 결제가 하나 남아 있다").isEqualTo(premium);

        refundByUser(userId, second);
        assertThat(planCode(userId)).isEqualTo(basic);
        assertThat(endAt(userId)).isEqualTo(paidUntil);
        assertThat(subscription(userId).get("status")).isEqualTo("ACTIVE");
    }

    /** 이용 기간이 끝나 갱신을 청구했지만 결제사가 거절했다 */
    private void pastDue(Long userId) {
        endedMinutesAgo(userId, 5);
        willAnswer(inv -> {
                    throw new PaymentGateway.ChargeException(
                            PaymentGateway.FailureType.SOFT_DECLINE, "DECLINED", "한도 초과");
                })
                .given(paymentGateway)
                .chargeWithSavedMethod(anyString(), anyString(), anyString(), anyLong(), anyString(), any());
        recurringBillingService.runRecurringBilling();
        assertThat(subscription(userId).get("status")).as("재현 전제").isEqualTo("PAST_DUE");
    }

    /** 이용 기간이 남은 채 청구일이 왔다 */
    private void billingDue(Long userId) {
        jdbcTemplate.update(
                "UPDATE subscriptions SET next_billing_at = ? WHERE user_id = ?",
                LocalDateTime.now().minusMinutes(1),
                userId);
    }

    /** 배치를 돌리면서, 청구 대상을 확인한 뒤 청구 기록을 남기기 직전에 beforeRecording 을 끼워 넣는다. */
    private void sweepWith(Runnable beforeRecording) {
        MethodBeforeAdvice gap = (method, args, target) -> {
            if (method.getName().equals("openAttempt")) {
                beforeRecording.run();
            }
        };
        Advised recorder = (Advised) attemptRecorder;
        recorder.addAdvice(0, gap);
        try {
            recurringBillingService.runRecurringBilling();
        } finally {
            recorder.removeAdvice(gap);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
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

    /** 종료 시각과 다음 청구일이 minutes 분 전인 상태 */
    private void endedMinutesAgo(Long userId, int minutes) {
        LocalDateTime end = LocalDateTime.now().minusMinutes(minutes);
        jdbcTemplate.update(
                "UPDATE subscriptions SET start_at = ?, end_at = ?, next_billing_at = ? WHERE user_id = ?",
                end.minusMonths(1),
                end,
                end,
                userId);
    }

    /** 결제수단이 있고 기본 플랜을 1개월 구독 중인 사용자 */
    private Long subscriber(String email) {
        return subscriber(email, basic);
    }

    private Long subscriber(String email, String planCode) {
        User user = userRepository.save(User.createLocalUser(email, "encoded", "테스터"));
        PaymentMethod method = PaymentMethod.createPaymentMethod(
                user, PaymentProvider.IMPORT, PaymentMethodType.KAKAO_PAY, "cuid_" + email);
        method.applyListingOptions(true, 1, null);
        paymentMethodRepository.save(method);
        subscribe(user.getId(), planCode);
        return user.getId();
    }

    /** 앞 순서의 행을 쥔 채 path 를 부르고, path 가 기다리는 동안 구독 행을 바로 잠글 수 있는지 본다. */
    private void assertSubscriptionFreeWhileWaitingFor(String lockSql, Long userId, Runnable path) throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> running = new TransactionTemplate(transactionManager).execute(tx -> {
                jdbcTemplate.queryForList(lockSql);
                Future<?> started = pool.submit(path);
                awaitLockWaitOrDone(started);
                assertThat(started.isDone()).as("앞 순서의 행을 기다려야 한다").isFalse();
                jdbcTemplate.queryForList("SELECT id FROM subscriptions WHERE user_id = ? FOR UPDATE NOWAIT", userId);
                return started;
            });
            running.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    /** 다른 스레드의 트랜잭션이 행 락을 기다리기 시작했거나 끝날 때까지 기다린다. */
    private void awaitLockWaitOrDone(Future<?> other) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!other.isDone()) {
            Integer waiting = observer()
                    .queryForObject(
                            "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("락 대기도 종료도 관측되지 않았다");
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    /** 행 락을 기다리는 세션이 count 개가 될 때까지 기다린다. */
    private void awaitLockWaiters(int count) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4); // 서비스의 락 대기 상한(5초)보다 짧아야 한다
        while (observer()
                        .queryForObject(
                                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Integer.class)
                < count) {
            if (System.nanoTime() > deadline) {
                throw new IllegalStateException("락 대기 " + count + "건이 관측되지 않았다");
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
        }
    }

    /**
     * 락 관측용 별도 커넥션. 호출 스레드의 트랜잭션을 쓰지 않는다
     * (pg_stat_activity 는 트랜잭션 안에서 처음 읽은 스냅샷을 계속 돌려준다).
     */
    private JdbcTemplate observer() {
        return new JdbcTemplate(
                new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private void scheduleDowngrade(Long userId) {
        MembershipPlanChangeRequestDto request = new MembershipPlanChangeRequestDto();
        request.setNewPlanCode(basic);
        membershipCommandService.changePlan(userId, request);
    }

    /** 프리미엄으로 올리는 차액 결제창을 연다(PENDING 결제가 생긴다) */
    private Long prorationCheckout(Long userId) {
        return prorationCheckout(userId, KEY_1);
    }

    private Long prorationCheckout(Long userId, String key) {
        return (Long) prorationPaymentService
                .createProrationCheckout(userId, prorationRequest(key))
                .get("paymentId");
    }

    /** 차액 결제창을 열고 확정 요청 없이 대사 대상 시각(5분)을 넘긴 상태 */
    private Long abandonedProrationCheckout(Long userId) {
        Long paymentId = prorationCheckout(userId);
        createdMinutesAgo(paymentId, 6);
        return paymentId;
    }

    private void createdMinutesAgo(Long paymentId, int minutes) {
        jdbcTemplate.update(
                "UPDATE payments SET created_at = ? WHERE id = ?",
                LocalDateTime.now().minusMinutes(minutes),
                paymentId);
    }

    /** 확정되지 못한 환불 시도를 대사 대상 시각(10분)보다 오래된 것으로 만든다 */
    private void staleRefundClaims() {
        jdbcTemplate.update(
                "UPDATE idempotency_keys SET created_at = ? WHERE status = 'CLAIMED'",
                LocalDateTime.now().minusMinutes(11));
    }

    private void assertRefundConflict(Throwable thrown) {
        assertThat(thrown).isInstanceOf(ResponseStatusException.class);
        assertThat(((ResponseStatusException) thrown).getStatusCode().value()).isEqualTo(409);
        assertThat(((ResponseStatusException) thrown).getReason()).contains("전액 환불");
    }

    /** 결제사 역조회가 돌려줄 결제 기록 */
    private void givenGatewayRecord(PaymentGateway.ReconcileStatus status, long amount) {
        givenGatewayRecord(status, amount, "imp_1");
    }

    private void givenGatewayRecord(PaymentGateway.ReconcileStatus status, long amount, String impUid) {
        PaymentGateway.ReconcileResult record = new PaymentGateway.ReconcileResult();
        record.found = true;
        record.status = status;
        record.providerPaymentId = impUid;
        record.amount = amount;
        given(paymentGateway.findPaymentBySessionId(any())).willReturn(record);
    }

    private ProrationPaymentRequestDto prorationRequest(String key) {
        ProrationPaymentRequestDto request = new ProrationPaymentRequestDto();
        request.setPlanCode(premium);
        request.setIdempotencyKey(key);
        return request;
    }

    private int checkoutStatus(Long userId, ProrationPaymentRequestDto request) {
        Throwable thrown = catchThrowable(() -> prorationPaymentService.createProrationCheckout(userId, request));
        assertThat(thrown).isInstanceOf(ResponseStatusException.class);
        return ((ResponseStatusException) thrown).getStatusCode().value();
    }

    /** 결제창에서 결제를 마친 뒤의 확정 호출(결제사 재검증은 통과한다) */
    private Map<String, Object> completeProration(Long userId, Long paymentId, String impUid) {
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willReturn(true);
        return prorationPaymentService.completeProrationPayment(userId, paymentId, impUid);
    }

    private int confirmStatus(Long userId, Long paymentId) {
        Throwable thrown = catchThrowable(() -> completeProration(userId, paymentId, "imp_1"));
        assertThat(thrown).isInstanceOf(ResponseStatusException.class);
        return ((ResponseStatusException) thrown).getStatusCode().value();
    }

    /** 결제사 재검증을 통과하는 결제를 일반 결제 확정으로 보냈을 때의 응답 상태 */
    private int checkoutConfirmStatus(Long userId, Long paymentId) {
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willReturn(true);
        Throwable thrown = catchThrowable(() -> paymentCommandService.completePayment(userId, paymentId, "imp_1"));
        assertThat(thrown).isInstanceOf(ResponseStatusException.class);
        return ((ResponseStatusException) thrown).getStatusCode().value();
    }

    private MembershipCancelMembershipRequestDto cancelRequest(String key) {
        MembershipCancelMembershipRequestDto request = new MembershipCancelMembershipRequestDto();
        request.idempotencyKey = key;
        return request;
    }

    private void assertRefundNotice(Map<String, Object> response, Long paymentId) {
        assertThat(response).containsEntry("success", false).containsEntry("paymentId", paymentId);
        assertThat((String) response.get("errorMessage")).contains("전액 환불");
    }

    /** 영수증 메일이 나가는 결제 */
    private List<Long> receiptPayments() {
        return jdbcTemplate.queryForList("SELECT aggregate_id::bigint FROM outbox_events", Long.class);
    }

    /** 적재된 영수증 메일 수 */
    private Integer receipts() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM outbox_events", Integer.class);
    }

    /** 결제사가 환불을 접수하는 동안 action 을 실행한다 */
    private void givenRefund(Runnable action) {
        willAnswer(invocation -> {
                    action.run();
                    return new PaymentGateway.RefundResult();
                })
                .given(paymentGateway)
                .issueRefund(any(), anyLong());
    }

    private String refundClaimStatus(Long paymentId) {
        return observer()
                .queryForObject(
                        "SELECT status FROM idempotency_keys WHERE key_value = ?",
                        String.class,
                        "payment.refund:" + paymentId);
    }

    private Integer prorationPayments() {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM payments WHERE provider_session_id LIKE 'proration_%'", Integer.class);
    }

    private long prorationAmount(Long paymentId) {
        return jdbcTemplate.queryForObject("SELECT price_amount FROM payments WHERE id = ?", Long.class, paymentId);
    }

    /** 결제창이 열려 있는 체크아웃 결제. 구독이 있으면 체크아웃 API 는 막히므로 구독 전에 연 결제창을 행으로 만든다. */
    private Long openCheckout(Long userId, String planCode) {
        return jdbcTemplate.queryForObject(
                """
                INSERT INTO payments (user_id, plan_id, provider, provider_session_id,
                                      price_amount, price_currency, status, created_at, updated_at)
                SELECT ?, id, 'IMPORT', 'order_' || nextval('payments_id_seq'), price_monthly_vat_included, 'KRW', 'PENDING', ?, ?
                  FROM plans WHERE code = ?
                RETURNING id
                """,
                Long.class,
                userId,
                LocalDateTime.now(),
                LocalDateTime.now(),
                planCode);
    }

    /** 기본 플랜 체크아웃 결제 행 */
    private Long checkoutPayment(Long userId, String status) {
        return jdbcTemplate.queryForObject(
                """
                INSERT INTO payments (user_id, plan_id, provider, provider_session_id, provider_payment_id,
                                      price_amount, price_currency, status, paid_at, created_at, updated_at)
                VALUES (?, (SELECT id FROM plans WHERE code = ?), 'IMPORT', 'order_' || nextval('payments_id_seq'),
                        'imp_1', ?, 'KRW', ?, ?, ?, ?)
                RETURNING id
                """,
                Long.class,
                userId,
                basic,
                BASIC_PRICE,
                status,
                LocalDateTime.now(),
                LocalDateTime.now(),
                LocalDateTime.now());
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

    /** 결제사가 그 주문번호의 결제 기록이 없다고 답한다 */
    private void givenNoGatewayRecord() {
        given(paymentGateway.findPaymentBySessionId(any())).willReturn(new PaymentGateway.ReconcileResult());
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

    /** 결제사 원문 형식의 웹훅을 받는다. 결제사에 실제로 어떻게 남아 있는지는 givenGatewayRecord 로 정한다. */
    private void gatewayWebhook(Long paymentId, String impUid, String status) {
        given(paymentGateway.verifyWebhookBasicValidation(any(), any())).willReturn(true);
        paymentCommandService.processWebhook(new HttpHeaders(), webhookBody(paymentId, impUid, status));
    }

    private String webhookBody(Long paymentId, String impUid, String status) {
        return "{\"imp_uid\":\"" + impUid + "\",\"merchant_uid\":\"" + sessionId(paymentId) + "\",\"status\":\""
                + status + "\"}";
    }

    /** 결제사가 승인한 결제의 paid 웹훅이 온다(재검증을 통과한다) */
    private void paidWebhook(Long paymentId) {
        given(paymentGateway.verifyPayment(any(), any(), anyLong())).willReturn(true);
        gatewayWebhook(paymentId, "imp_1", "paid");
    }

    /** 운영자가 결제사 콘솔에서 결제를 취소해 취소 웹훅이 온다 */
    private void cancelInConsole(Long paymentId, String impUid) {
        givenGatewayRecord(PaymentGateway.ReconcileStatus.CANCELLED, prorationAmount(paymentId), impUid);
        gatewayWebhook(paymentId, impUid, "cancelled");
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

    private String sessionId(Long paymentId) {
        return jdbcTemplate.queryForObject(
                "SELECT provider_session_id FROM payments WHERE id = ?", String.class, paymentId);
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

    /** 유예가 지났거나 연체·해지로 이용이 끊긴 뒤의 갱신: 지금부터 센다 */
    private void assertRenewedExactlyOnce(Long userId) {
        assertRebillApplied(userId);
        assertThat(endAt(userId))
                .as("지금부터 1개월")
                .isCloseTo(LocalDateTime.now().plusMonths(1), within(1, ChronoUnit.MINUTES));
    }

    /** 유예 중의 갱신: 앞선 종료 시각에 이어진다 */
    private void assertRenewedExactlyOnce(Long userId, LocalDateTime ended) {
        assertRebillApplied(userId);
        assertThat(endAt(userId)).as("앞선 종료 시각부터 1개월").isEqualTo(ended.plusMonths(1));
    }

    private void assertRebillApplied(Long userId) {
        assertThat(paymentStatus(rebillPayment(userId))).isEqualTo("SUCCEEDED");
        assertThat(subscriptionRows(userId)).as("구독 행 수").isEqualTo(1);
        assertThat(subscription(userId).get("status")).isEqualTo("ACTIVE");
    }
}
