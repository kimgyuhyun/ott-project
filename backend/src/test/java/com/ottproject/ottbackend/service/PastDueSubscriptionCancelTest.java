package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.controller.MembershipController;
import com.ottproject.ottbackend.dto.MembershipCancelMembershipRequestDto;
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.Payment;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
import com.ottproject.ottbackend.enums.PaymentProvider;
import com.ottproject.ottbackend.enums.PaymentStatus;
import com.ottproject.ottbackend.enums.PlanChangeType;
import com.ottproject.ottbackend.mybatis.MembershipQueryMapper;
import com.ottproject.ottbackend.mybatis.MembershipSubscriptionQueryMapper;
import com.ottproject.ottbackend.repository.IdempotencyKeyRepository;
import com.ottproject.ottbackend.repository.MembershipPlanRepository;
import com.ottproject.ottbackend.repository.MembershipSubscriptionRepository;
import com.ottproject.ottbackend.repository.MyBatisSliceTestSupport;
import com.ottproject.ottbackend.repository.PaymentRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import com.ottproject.ottbackend.util.SecurityUtil;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 결제 실패로 재시도 중(PAST_DUE)인 구독의 사용자 해지 (실제 PostgreSQL, 실제 커밋)
 *
 * 왜 이 테스트가 필요한가
 * - 해지 API 는 구독을 findActiveEffectiveByUser(status=ACTIVE, endAt>=now) 로만 찾는다.
 *   PAST_DUE 는 상태 조건에서 빠지고, 정기결제 배치가 만든 PAST_DUE 는 청구일=만료일이라 기간 조건에서도 빠진다.
 *   그래서 재시도 중인 사용자가 해지를 누르면 400 "유효한 구독이 없습니다"가 나고, 남은 재시도에서 계속 청구된다.
 * - 원인이 JPQL 의 WHERE 조건이라 목으로는 재현되지 않는다. 실제 DB 에 걸어 확인한다.
 * - 해지 뒤 정기결제 스윕(findSubscriptionsForBilling)이 그 구독을 다시 뽑지 않는지도 실제 매퍼 XML 로 확인한다.
 *
 * Docker 가 없으면 컨테이너를 못 띄운다. Testcontainers 가 그 경우 조건부로 테스트를 건너뛴다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 컨테이너 URL 을 쓰기 위해 자동 대체를 끈다
@Import({
    MyBatisSliceTestSupport.class,
    MembershipCommandService.class,
    MembershipReadService.class,
    MembershipNotificationService.class,
    RecurringBillingService.class,
    PastDueSubscriptionCancelTest.Metrics.class
})
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그. 컨테이너를 띄우는 값이 비싸서 편집 직후 되먹임용 실행에서는 뺀다.
@TestPropertySource(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 서비스가 자기 트랜잭션으로 실제 커밋하게 한다
class PastDueSubscriptionCancelTest {

    @TestConfiguration
    static class Metrics {
        @Bean
        SimpleMeterRegistry meterRegistry() {
            return new SimpleMeterRegistry();
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper().findAndRegisterModules();
        }
    }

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

    @Autowired
    private MembershipCommandService service;

    @Autowired
    private MembershipSubscriptionRepository subscriptionRepository;

    @Autowired
    private MembershipSubscriptionQueryMapper queryMapper;

    @Autowired
    private MembershipQueryMapper membershipQueryMapper;

    @Autowired
    private MembershipReadService readService;

    @Autowired
    private RecurringBillingService billingService;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private IdempotencyKeyRepository idempotencyKeyRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private MembershipPlanRepository planRepository;

    @MockitoBean
    private JavaMailSender mailSender;

    @MockitoBean
    private PaymentGateway gateway;

    @MockitoBean
    private BillingAttemptRecorder attemptRecorder;

    @MockitoBean
    private BillingRetryPublisher retryPublisher;

    private User user;
    private MembershipPlan plan;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        idempotencyKeyRepository.deleteAll();
        paymentRepository.deleteAll();
        subscriptionRepository.deleteAll();
        userRepository.deleteAll();

        user = userRepository.save(User.createLocalUser("pastdue@example.com", "encoded", "테스터"));
        plan = planRepository.findByCode("BASIC_MONTHLY").orElseThrow();
        SecurityUtil security = mock(SecurityUtil.class);
        given(security.requireCurrentUserId(any())).willReturn(user.getId());
        mvc = MockMvcBuilders.standaloneSetup(new MembershipController(readService, service, security))
                .build();
    }

    /**
     * 정기결제 배치가 만드는 PAST_DUE: 청구일(=만료일)에 카드가 거절돼 1차 재시도를 기다리는 상태.
     * 만료일은 이미 지났고, 다음 스윕은 +3일 뒤로 잡혀 있다.
     */
    private Long savePastDueFromBatch(LocalDateTime now) {
        MembershipSubscription sub = MembershipSubscription.createSubscription(
                user, plan, now.minusMonths(1).minusHours(1), now.minusHours(1));
        sub.recordDeclinedCharge(now.minusHours(1), "CARD_DECLINED", "1차 청구 실패"); // → PAST_DUE, retryCount=1
        sub.scheduleNextBillingAt(now.plusDays(3));
        return subscriptionRepository.save(sub).getId();
    }

    /**
     * 만료일이 남아 있는데 연체로 표시된 구독.
     */
    private Long savePastDueWithTimeLeft(LocalDateTime now) {
        MembershipSubscription sub =
                MembershipSubscription.createSubscription(user, plan, now.minusDays(5), now.plusDays(25));
        sub.scheduleNextBillingAt(now.plusDays(25));
        sub.markPastDue();
        return subscriptionRepository.save(sub).getId();
    }

    private static MembershipCancelMembershipRequestDto noKey() {
        return new MembershipCancelMembershipRequestDto();
    }

    @Test
    @DisplayName("배치가 만든 PAST_DUE(만료일 지남) 구독도 해지된다 - 자동갱신이 꺼져 남은 재시도가 청구되지 않는다")
    void cancelStopsRenewalOfPastDueFromBatch() {
        Long id = savePastDueFromBatch(LocalDateTime.now());

        Throwable thrown = catchThrowable(() -> service.cancel(user.getId(), noKey()));

        assertThat(thrown).isNull();
        assertThat(subscriptionRepository.findById(id)).get().satisfies(sub -> assertThat(sub.isAutoRenew())
                .isFalse());
        assertImmediateCancellation(id);
    }

    @Test
    @DisplayName("만료일이 남은 PAST_DUE 구독도 해지된다")
    void cancelStopsRenewalOfPastDueWithTimeLeft() {
        Long id = savePastDueWithTimeLeft(LocalDateTime.now());

        Throwable thrown = catchThrowable(() -> service.cancel(user.getId(), noKey()));

        assertThat(thrown).isNull();
        assertThat(subscriptionRepository.findById(id)).get().satisfies(sub -> assertThat(sub.isAutoRenew())
                .isFalse());
        assertImmediateCancellation(id);
    }

    @Test
    @DisplayName("자동갱신이 꺼진 PAST_DUE 구독은 정기결제 스윕 대상에서 빠진다 - 켜진 구독은 그대로 뽑힌다")
    void sweepSkipsPastDueWithAutoRenewOff() {
        LocalDateTime now = LocalDateTime.now();
        Long renewing = savePastDueFromBatch(now);

        User other = userRepository.save(User.createLocalUser("canceled@example.com", "encoded", "테스터"));
        MembershipSubscription canceled = MembershipSubscription.createSubscription(
                other, plan, now.minusMonths(1).minusHours(1), now.minusHours(1));
        canceled.recordDeclinedCharge(now.minusHours(1), "CARD_DECLINED", "1차 청구 실패");
        canceled.scheduleNextBillingAt(now.plusDays(3));
        canceled.scheduleCancellationAtPeriodEnd(); // 사용자 해지: autoRenew=false, cancelAtPeriodEnd=true
        subscriptionRepository.save(canceled);

        List<Long> picked = queryMapper
                .findSubscriptionsForBilling(
                        List.of(
                                MembershipSubscriptionStatus.ACTIVE.name(),
                                MembershipSubscriptionStatus.PAST_DUE.name()),
                        now.plusDays(4)) // 둘 다 스윕 시각이 도래한 시점
                .stream()
                .map(MembershipSubscription::getId)
                .toList();

        assertThat(picked).containsExactly(renewing);
    }

    @Test
    @DisplayName(
            "should return 200 and persist immediate cancellation when a batch-created past-due subscription has expired")
    void cancelPastDueFromBatchViaHttp() throws Exception {
        Long id = savePastDueFromBatch(LocalDateTime.now());

        cancelViaHttp().andExpect(status().isOk());

        assertImmediateCancellation(id);
    }

    @Test
    @DisplayName("should return 200 and persist immediate cancellation when a past-due subscription has time remaining")
    void cancelPastDueWithTimeLeftViaHttp() throws Exception {
        Long id = savePastDueWithTimeLeft(LocalDateTime.now());

        cancelViaHttp().andExpect(status().isOk());

        assertImmediateCancellation(id);
    }

    @Test
    @DisplayName("should stop renewal on every eligible row when active and past-due subscriptions coexist")
    void cancelAllEligibleSubscriptions() throws Exception {
        LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime activeEnd = now.plusDays(10);
        Long activeId = subscriptionRepository
                .save(MembershipSubscription.createSubscription(user, plan, now.minusDays(20), activeEnd))
                .getId();
        Long batchId = savePastDueFromBatch(now);
        Long withTimeLeftId = savePastDueWithTimeLeft(now);

        cancelViaHttp().andExpect(status().isOk());

        assertThat(subscriptionRepository.findById(activeId)).get().satisfies(active -> {
            assertThat(active.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
            assertThat(active.getEndAt()).isEqualTo(activeEnd);
            assertThat(active.isCancelAtPeriodEnd()).isTrue();
            assertThat(active.isAutoRenew()).isFalse();
        });
        assertImmediateCancellation(batchId);
        assertImmediateCancellation(withTimeLeftId);
    }

    @Test
    @DisplayName("should omit the canceled subscription when its next billing date has passed")
    void sweepSkipsSubscriptionCanceledByUser() {
        LocalDateTime now = LocalDateTime.now();
        Long canceledId = savePastDueFromBatch(now);
        service.cancel(user.getId(), noKey());
        Long renewingId = savePastDueFromBatch(now);

        assertImmediateCancellation(canceledId);
        assertThat(queryMapper.findSubscriptionsForBilling(List.of("ACTIVE", "PAST_DUE"), now.plusDays(4)))
                .extracting(MembershipSubscription::getId)
                .containsExactly(renewingId);
    }

    @Test
    @DisplayName(
            "should send one past-due cancellation email with the specified copy when multiple past-due rows are canceled")
    void cancelSendsOnePastDueNoticeAndClearsPlanChange() {
        LocalDateTime now = LocalDateTime.now();
        Long batchId = savePastDueFromBatch(now);
        Long withTimeLeftId = savePastDueWithTimeLeft(now);
        MembershipSubscription scheduled =
                subscriptionRepository.findById(withTimeLeftId).orElseThrow();
        scheduled.schedulePlanChange(plan, now.plusDays(20), PlanChangeType.DOWNGRADE);
        subscriptionRepository.save(scheduled);

        service.cancel(user.getId(), noKey());

        assertImmediateCancellation(batchId);
        assertImmediateCancellation(withTimeLeftId);
        assertThat(subscriptionRepository.findById(withTimeLeftId)).get().satisfies(canceled -> {
            assertThat(canceled.getNextPlan()).isNull();
            assertThat(canceled.getPlanChangeScheduledAt()).isNull();
            assertThat(canceled.getChangeType()).isNull();
        });
        var message = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(message.capture());
        verifyNoMoreInteractions(mailSender);
        assertThat(message.getValue().getSubject()).isEqualTo("[OTT] 멤버십 정기결제 해지 안내");
        assertThat(message.getValue().getText())
                .isEqualTo("결제가 완료되지 않은 상태에서 정기결제를 해지하셨습니다. 이후 결제 재시도는 진행되지 않습니다. "
                        + "결제가 실패한 시점부터 멤버십 혜택은 이용할 수 없으며, 다시 이용하시려면 새로 구독해 주세요.");
    }

    @Test
    @DisplayName("should return past due when a batch-created past-due subscription has expired")
    void myMembershipReturnsExpiredPastDueViaHttp() throws Exception {
        savePastDueFromBatch(LocalDateTime.now());

        mvc.perform(get("/api/users/me/membership"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAST_DUE"));
    }

    @Test
    @DisplayName("should select an expired past-due subscription ahead of a refunded subscription")
    void myMembershipPrefersPastDueOverRefundedSubscription() {
        LocalDateTime now = LocalDateTime.now();
        savePastDueFromBatch(now);
        MembershipSubscription refunded =
                MembershipSubscription.createSubscription(user, plan, now.minusDays(5), now.plusDays(25));
        refunded.applyImmediateCancellation(now.minusSeconds(1));
        subscriptionRepository.save(refunded);

        var membership = membershipQueryMapper.findMyMembership(user.getId(), now);

        assertThat(membership.status).isEqualTo(MembershipSubscriptionStatus.PAST_DUE);
    }

    @Test
    @DisplayName("should select the past-due subscription when period-end cancellation takes effect")
    void myMembershipPrefersPastDueAtScheduledCancellationTime() {
        LocalDateTime end = LocalDateTime.of(2026, 12, 15, 12, 0);
        savePastDueFromBatch(end);
        MembershipSubscription ending = MembershipSubscription.createSubscription(user, plan, end.minusDays(5), end);
        ending.scheduleCancellationAtPeriodEnd();
        subscriptionRepository.save(ending);

        var membership = membershipQueryMapper.findMyMembership(user.getId(), end);

        assertThat(membership.status).isEqualTo(MembershipSubscriptionStatus.PAST_DUE);
    }

    @Test
    @DisplayName("should immediately cancel when the past-due subscription ends at the cancellation time")
    void cancelPastDueAtEndTime() {
        LocalDateTime end = LocalDateTime.of(2026, 12, 15, 12, 0);
        Long id = savePastDueFromBatch(end.plusHours(1));

        try (MockedStatic<LocalDateTime> clock =
                org.mockito.Mockito.mockStatic(LocalDateTime.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
            clock.when(LocalDateTime::now).thenReturn(end);
            service.cancel(user.getId(), noKey());
        }

        assertImmediateCancellation(id);
        assertThat(subscriptionRepository.findById(id).orElseThrow().getCanceledAt())
                .isEqualTo(end);
    }

    @Test
    @DisplayName("should report past due before at and after the end time when a past-due row is present")
    void myMembershipFindsPastDueAtEveryEndBoundary() {
        LocalDateTime end = LocalDateTime.of(2026, 12, 15, 12, 0);
        savePastDueFromBatch(end.plusHours(1));

        for (LocalDateTime at : List.of(end.minusSeconds(1), end, end.plusSeconds(1))) {
            var membership = membershipQueryMapper.findMyMembership(user.getId(), at);
            assertThat(membership).as("membership at %s", at).isNotNull();
            assertThat(membership.status).as("status at %s", at).isEqualTo(MembershipSubscriptionStatus.PAST_DUE);
        }
    }

    @Test
    @DisplayName(
            "should wait and retain the committed active renewal when cancellation tries to read before charge finalization commits")
    void cancelWaitsForCommittedRenewal() throws Exception {
        LocalDateTime chargeAt = LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS);
        LocalDateTime renewedEnd = chargeAt.plusMonths(1);
        Long subscriptionId = savePastDueFromBatch(chargeAt);
        Payment charge = Payment.createPendingPayment(
                user, plan, PaymentProvider.IMPORT, "issue-272-renewal", new Money(9900L, "KRW"));
        ReflectionTestUtils.setField(charge, "createdAt", chargeAt);
        ReflectionTestUtils.setField(charge, "updatedAt", chargeAt);
        Long paymentId = paymentRepository.save(charge).getId();
        var outcome = new RecurringBillingService.ChargeOutcome(
                RecurringBillingService.ChargeOutcome.Result.CHARGED,
                paymentId,
                "issue-272-provider-payment",
                chargeAt,
                "https://example.com/receipt",
                null,
                null);
        var renewalWritten = new CountDownLatch(1);
        var releaseRenewal = new CountDownLatch(1);
        var tx = new TransactionTemplate(transactionManager);
        long started = System.nanoTime();

        try (var workers = Executors.newFixedThreadPool(2)) {
            var renewal = workers.submit(() -> tx.executeWithoutResult(status -> {
                billingService.finishCharge(subscriptionId, outcome, chargeAt);
                renewalWritten.countDown();
                await().atMost(Duration.ofSeconds(10)).until(() -> releaseRenewal.getCount() == 0);
            }));
            try {
                assertThat(renewalWritten.await(10, TimeUnit.SECONDS)).isTrue();
                var cancellation = workers.submit(
                        () -> cancelViaHttp().andReturn().getResponse().getStatus());
                await().atMost(Duration.ofSeconds(3)).until(() -> cancellation.isDone() || cancelIsWaitingForRow());
                assertThat(cancellation.isDone())
                        .as("cancellation waits before renewal commits")
                        .isFalse();
                assertThat(cancelIsWaitingForRow())
                        .as("PostgreSQL reports a row lock wait")
                        .isTrue();
                releaseRenewal.countDown();
                renewal.get(10, TimeUnit.SECONDS);
                assertThat(cancellation.get(10, TimeUnit.SECONDS)).isEqualTo(200);
            } finally {
                releaseRenewal.countDown();
            }
        }

        var persisted = subscriptionRepository.findById(subscriptionId).orElseThrow();
        var payment = paymentRepository.findById(paymentId).orElseThrow();
        System.out.printf(
                "renewal race: status=%s endAt=%s autoRenew=%s payment=%s lostRenewals=%d runs=1 workers=2 elapsedMs=%d%n",
                persisted.getStatus(),
                persisted.getEndAt(),
                persisted.isAutoRenew(),
                payment.getStatus(),
                renewedEnd.equals(persisted.getEndAt()) ? 0 : 1,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        assertThat(persisted.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        assertThat(persisted.getEndAt()).isEqualTo(renewedEnd);
        assertThat(persisted.isAutoRenew()).isFalse();
        assertThat(persisted.isCancelAtPeriodEnd()).isTrue();
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
    }

    private boolean cancelIsWaitingForRow() {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                """
                select exists(select 1 from pg_stat_activity
                    where datname = current_database() and wait_event_type = 'Lock'
                    and cardinality(pg_blocking_pids(pid)) > 0
                    and query ilike '%subscriptions%' and query ilike '%for %update%')
                """,
                Boolean.class));
    }

    private ResultActions cancelViaHttp() throws Exception {
        return mvc.perform(post("/api/memberships/cancel")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"));
    }

    private void assertImmediateCancellation(Long id) {
        assertThat(subscriptionRepository.findById(id)).get().satisfies(canceled -> {
            assertThat(canceled.getStatus()).isEqualTo(MembershipSubscriptionStatus.CANCELED);
            assertThat(canceled.isAutoRenew()).isFalse();
            assertThat(canceled.getCanceledAt()).isNotNull();
        });
    }
}
