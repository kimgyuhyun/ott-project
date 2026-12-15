package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.ottproject.ottbackend.dto.MembershipCancelMembershipRequestDto;
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
import com.ottproject.ottbackend.mybatis.MembershipSubscriptionQueryMapper;
import com.ottproject.ottbackend.repository.IdempotencyKeyRepository;
import com.ottproject.ottbackend.repository.MembershipPlanRepository;
import com.ottproject.ottbackend.repository.MembershipSubscriptionRepository;
import com.ottproject.ottbackend.repository.MyBatisSliceTestSupport;
import com.ottproject.ottbackend.repository.UserRepository;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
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
@Import({MyBatisSliceTestSupport.class, MembershipCommandService.class}) // 스윕 매퍼 XML 을 실제로 실행한다
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그. 컨테이너를 띄우는 값이 비싸서 편집 직후 되먹임용 실행에서는 뺀다.
@TestPropertySource(
        properties = {
            "spring.flyway.enabled=false",
            "spring.jpa.hibernate.ddl-auto=create", // create-drop 이 아니다: 종료 시 drop DDL 이 이미 내려간 컨테이너에 붙으려다 30초를 버린다
            "spring.jpa.properties.hibernate.hbm2ddl.halt_on_error=true"
        })
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 서비스가 자기 트랜잭션으로 실제 커밋하게 한다
class PastDueSubscriptionCancelTest {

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
    private IdempotencyKeyRepository idempotencyKeyRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private MembershipPlanRepository planRepository;

    @MockitoBean
    private MembershipNotificationService notificationService;

    private User user;
    private MembershipPlan plan;

    @BeforeEach
    void setUp() {
        idempotencyKeyRepository.deleteAll();
        subscriptionRepository.deleteAll();
        planRepository.deleteAll();
        userRepository.deleteAll();

        user = userRepository.save(User.createLocalUser("pastdue@example.com", "encoded", "테스터"));
        plan = planRepository.save(MembershipPlan.createBasicPlan("Basic", "설명", new Money(9900L, "KRW"), 1));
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
     * 결제 실패 웹훅이 만드는 PAST_DUE: ACTIVE 이던 구독이 만료일 전에 연체로 바뀐 상태.
     */
    private Long savePastDueFromWebhook(LocalDateTime now) {
        MembershipSubscription sub =
                MembershipSubscription.createSubscription(user, plan, now.minusDays(5), now.plusDays(25));
        sub.scheduleNextBillingAt(now.plusDays(25));
        sub.applyPaymentFailure(now); // → PAST_DUE, retryCount 는 그대로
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
    }

    @Test
    @DisplayName("웹훅이 만든 PAST_DUE(만료일 전) 구독도 해지된다")
    void cancelStopsRenewalOfPastDueFromWebhook() {
        Long id = savePastDueFromWebhook(LocalDateTime.now());

        Throwable thrown = catchThrowable(() -> service.cancel(user.getId(), noKey()));

        assertThat(thrown).isNull();
        assertThat(subscriptionRepository.findById(id)).get().satisfies(sub -> assertThat(sub.isAutoRenew())
                .isFalse());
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
}
