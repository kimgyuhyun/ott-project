package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mockStatic;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.dto.MembershipSubscribeRequestDto;
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.Payment;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.PaymentProvider;
import com.ottproject.ottbackend.repository.IdempotencyKeyRepository;
import com.ottproject.ottbackend.repository.MembershipPlanRepository;
import com.ottproject.ottbackend.repository.MembershipSubscriptionRepository;
import com.ottproject.ottbackend.repository.OutboxEventRepository;
import com.ottproject.ottbackend.repository.PaymentRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 결제일이 짧은 달을 지나도 가입한 날짜로 돌아오는지 확인한다.
 *
 * - 종료일에 이어 붙이는 결제는 기준일을 지키고, 지금부터 새로 세는 결제는 기준일을 그날로 바꾼다.
 * - 날짜가 핵심이라 시각을 고정한다. 자동 청구는 기준 시각을 넘겨받고, 직접 결제는 LocalDateTime.now 를 고정한다.
 */
@ExtendWith(MockitoExtension.class)
class BillingDayTest {

    private static final long SUB_ID = 10L;
    private static final long PAYMENT_ID = 777L;

    @Mock
    private MembershipSubscriptionRepository subscriptionRepository;

    @Mock
    private MembershipPlanRepository planRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private IdempotencyKeyRepository idempotencyKeyRepository;

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    @InjectMocks
    private RecurringBillingService billing;

    @InjectMocks
    private MembershipCommandService membership;

    private User user;
    private MembershipPlan plan;
    private MembershipSubscription sub;

    @BeforeEach
    void setUp() {
        user = User.reference(1L);
        plan = MembershipPlan.createBasicPlan("BASIC", "기본 플랜", new Money(9900L, "KRW"), 1);
        ReflectionTestUtils.setField(plan, "id", 5L);
        lenient().when(userRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(user));
        lenient().when(planRepository.findByCode("BASIC")).thenReturn(Optional.of(plan));
        lenient()
                .when(subscriptionRepository.save(any(MembershipSubscription.class)))
                .thenAnswer(inv -> track(inv.getArgument(0)));
    }

    @ParameterizedTest
    @CsvSource({
        "2027-01-31T10:30, 2027-02-28T10:30, 2027-03-31T10:30, 2027-04-30T10:30, 2027-05-31T10:30",
        "2028-01-31T10:30, 2028-02-29T10:30, 2028-03-31T10:30, 2028-04-30T10:30, 2028-05-31T10:30",
        "2027-01-30T10:30, 2027-02-28T10:30, 2027-03-30T10:30, 2027-04-30T10:30, 2027-05-30T10:30",
        "2027-01-29T10:30, 2027-02-28T10:30, 2027-03-29T10:30, 2027-04-29T10:30, 2027-05-29T10:30",
        "2027-01-15T10:30, 2027-02-15T10:30, 2027-03-15T10:30, 2027-04-15T10:30, 2027-05-15T10:30"
    })
    @DisplayName("자동 청구로 이어진 구독의 결제일은 그 달의 말일과 가입한 날 중 이른 날이다")
    void autoBillingKeepsBillingDay(
            LocalDateTime start, LocalDateTime first, LocalDateTime second, LocalDateTime third, LocalDateTime fourth) {
        subscribeAt(start);
        assertThat(sub.getEndAt()).isEqualTo(first);

        for (LocalDateTime next : new LocalDateTime[] {second, third, fourth}) {
            LocalDateTime cycle = sub.getEndAt();
            chargeApprovedAt(cycle.plusMinutes(20));

            assertThat(sub.getEndAt()).isEqualTo(next);
            assertThat(sub.getNextBillingAt()).isEqualTo(next);
            // 지난 주기의 주문번호가 새 주기의 것으로 읽히면, 늦게 확정된 청구가 기간을 한 번 더 준다
            assertThat(RebillMerchantUid.isForCycle(RebillMerchantUid.create(SUB_ID, cycle, 0, 1L), next))
                    .isFalse();
        }
    }

    @Test
    @DisplayName("청구가 자정을 넘겨 승인돼도 유예 안이면 결제일이 다음 날이나 다음 달로 밀리지 않는다")
    void chargeApprovedAfterMidnight_keepsBillingDay() {
        subscribeAt(LocalDateTime.parse("2026-12-31T23:50"));

        chargeApprovedAt(LocalDateTime.parse("2027-02-01T00:10"));
        assertThat(sub.getEndAt()).isEqualTo("2027-02-28T23:50");

        chargeApprovedAt(LocalDateTime.parse("2027-03-01T23:50")); // 유예의 끝
        assertThat(sub.getEndAt()).isEqualTo("2027-03-31T23:50");
    }

    @Test
    @DisplayName("유예가 지나 이용이 끊긴 뒤 승인된 청구는 승인된 때부터 세고 결제일도 그날로 바뀐다")
    void chargeApprovedAfterGrace_resetsBillingDay() {
        subscribeAt(LocalDateTime.parse("2026-12-31T10:00"));

        chargeApprovedAt(LocalDateTime.parse("2027-02-01T10:01"));
        assertThat(sub.getEndAt()).isEqualTo("2027-03-01T10:01");

        chargeApprovedAt(LocalDateTime.parse("2027-03-01T10:20"));
        assertThat(sub.getEndAt()).isEqualTo("2027-04-01T10:01");
    }

    @Test
    @DisplayName("연체로 이용이 끊긴 뒤 재시도가 승인되면 승인된 때부터 세고 결제일도 그날로 바뀐다")
    void retryApproved_resetsBillingDay() {
        subscribeAt(LocalDateTime.parse("2026-12-31T10:00"));
        sub.recordDeclinedCharge(LocalDateTime.parse("2027-01-31T10:10"), "DECLINED", "한도 초과");

        chargeApprovedAt(LocalDateTime.parse("2027-02-01T09:00"));
        assertThat(sub.getEndAt()).isEqualTo("2027-03-01T09:00");
    }

    @Test
    @DisplayName("이용 중에 같은 플랜을 더 결제하면 종료일에 이어 붙이고 결제일은 가입한 날을 지킨다")
    void extraPayment_keepsBillingDay() {
        subscribeAt(LocalDateTime.parse("2027-01-31T10:00"));

        subscribeAt(LocalDateTime.parse("2027-02-10T15:00"));
        assertThat(sub.getEndAt()).isEqualTo("2027-03-31T10:00");

        subscribeAt(LocalDateTime.parse("2027-02-11T15:00"));
        assertThat(sub.getEndAt()).isEqualTo("2027-04-30T10:00");
    }

    @Test
    @DisplayName("연체 뒤 직접 결제하면 결제일이 결제한 날로 바뀌고, 그다음부터 그날을 지킨다")
    void repayAfterPastDue_resetsBillingDay() {
        subscribeAt(LocalDateTime.parse("2026-12-15T10:00"));
        sub.recordDeclinedCharge(LocalDateTime.parse("2027-01-15T10:10"), "DECLINED", "한도 초과");

        subscribeAt(LocalDateTime.parse("2027-01-31T12:00"));
        assertThat(sub.getEndAt()).isEqualTo("2027-02-28T12:00");

        chargeApprovedAt(LocalDateTime.parse("2027-02-28T12:20"));
        assertThat(sub.getEndAt()).isEqualTo("2027-03-31T12:00");
    }

    @Test
    @DisplayName("구독이 끝난 뒤 다시 가입하면 결제일은 다시 가입한 날이다")
    void resubscribe_startsNewBillingDay() {
        subscribeAt(LocalDateTime.parse("2026-12-31T10:00"));
        sub.applyImmediateCancellation(LocalDateTime.parse("2027-01-10T10:00"));

        subscribeAt(LocalDateTime.parse("2027-02-28T12:00"));
        chargeApprovedAt(LocalDateTime.parse("2027-03-28T12:20"));

        assertThat(sub.getEndAt()).isEqualTo("2027-04-28T12:00");
    }

    @Test
    @DisplayName("기준일이 비어 있거나 종료일과 맞지 않는 구독은 종료일의 날짜로 이어진다")
    void missingOrStaleBillingDay_fallsBackToEndDay() {
        subscribeAt(LocalDateTime.parse("2027-01-31T10:00"));
        ReflectionTestUtils.setField(sub, "billingDay", null);
        chargeApprovedAt(LocalDateTime.parse("2027-02-28T10:20"));
        assertThat(sub.getEndAt()).isEqualTo("2027-03-28T10:00");

        ReflectionTestUtils.setField(sub, "billingDay", 31);
        ReflectionTestUtils.setField(sub, "endAt", LocalDateTime.parse("2027-04-12T10:00"));
        chargeApprovedAt(LocalDateTime.parse("2027-04-12T10:20"));
        assertThat(sub.getEndAt()).isEqualTo("2027-05-12T10:00");
    }

    @Test
    @DisplayName("기간을 한 주기 당기면 이어 붙이기 전의 종료일로 돌아간다")
    void movingBack_undoesExtension() {
        subscribeAt(LocalDateTime.parse("2027-02-28T10:00"));
        ReflectionTestUtils.setField(sub, "billingDay", 31);

        for (String end : new String[] {"2027-02-28T10:00", "2027-01-31T10:00", "2026-12-31T10:00"}) {
            sub.shortenTo(sub.endAtMovedBy(-1));
            assertThat(sub.getEndAt()).isEqualTo(end);
        }
    }

    private void subscribeAt(LocalDateTime at) {
        lenient()
                .when(subscriptionRepository.findTopByUser_IdOrderByStartAtDesc(1L))
                .thenAnswer(inv -> Optional.ofNullable(sub));
        MembershipSubscribeRequestDto request = new MembershipSubscribeRequestDto();
        request.planCode = "BASIC";
        try (MockedStatic<LocalDateTime> clock = mockStatic(LocalDateTime.class, CALLS_REAL_METHODS)) {
            clock.when(LocalDateTime::now).thenReturn(at);
            assertThat(membership.subscribe(1L, request)).isTrue();
        }
    }

    private MembershipSubscription track(MembershipSubscription saved) {
        ReflectionTestUtils.setField(saved, "id", SUB_ID);
        sub = saved;
        return saved;
    }

    private void chargeApprovedAt(LocalDateTime at) {
        Payment payment = Payment.createPendingPayment(
                user,
                plan,
                PaymentProvider.IMPORT,
                RebillMerchantUid.create(SUB_ID, sub.billingCycleAnchor(), 0, 1L),
                new Money(9900L, "KRW"));
        given(paymentRepository.findByIdForUpdate(anyLong())).willReturn(Optional.of(payment));
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        PaymentGateway.ChargeResult approved = new PaymentGateway.ChargeResult();
        approved.providerPaymentId = "imp_1";
        approved.paidAt = at;
        billing.finishCharge(SUB_ID, RecurringBillingService.ChargeOutcome.charged(PAYMENT_ID, approved), at);
    }
}
