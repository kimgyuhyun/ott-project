package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.dto.ProrationPaymentRequestDto;
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
import com.ottproject.ottbackend.repository.IdempotencyKeyRepository;
import com.ottproject.ottbackend.repository.MembershipPlanRepository;
import com.ottproject.ottbackend.repository.MembershipSubscriptionRepository;
import com.ottproject.ottbackend.repository.OutboxEventRepository;
import com.ottproject.ottbackend.repository.PaymentRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

/**
 * 차액 조회 테스트
 *
 * 지키려는 규칙
 * - 화면이 보여 주고 동의를 받는 금액은 결제창에 실제로 뜨는 금액과 같다.
 * - 결제창을 열 수 없는 상황이면 금액 대신 이유를 받는다.
 */
@ExtendWith(MockitoExtension.class)
class ProrationQuoteTest {

    private static final Long USER_ID = 1L;
    private static final String TARGET_CODE = "PREMIUM";

    @Mock
    private MembershipPlanRepository planRepository;

    @Mock
    private MembershipSubscriptionRepository subscriptionRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private IdempotencyKeyRepository idempotencyKeyRepository;

    @Mock
    private PaymentCommandService paymentCommandService;

    @Mock
    private PaymentGateway paymentGateway;

    @Mock
    private OutboxEventRepository outboxEventRepository;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private ProrationPaymentService service;

    @BeforeEach
    void setUp() {
        given(planRepository.findByCode(TARGET_CODE)).willReturn(Optional.of(plan(TARGET_CODE, 14900L)));
    }

    private static MembershipPlan plan(String name, long monthlyPrice) {
        return MembershipPlan.createBasicPlan(name, "테스트 플랜", new Money(monthlyPrice, "KRW"), 1);
    }

    private void subscribedTo(MembershipPlan plan, LocalDateTime endAt) {
        given(subscriptionRepository.findActiveEffectiveByUser(
                        eq(USER_ID), eq(MembershipSubscriptionStatus.ACTIVE), any()))
                .willReturn(Optional.of(MembershipSubscription.createSubscription(
                        User.reference(USER_ID), plan, endAt.minusMonths(1), endAt)));
    }

    private Object checkoutAmount() {
        given(idempotencyKeyRepository.saveAndFlush(any())).willAnswer(call -> call.getArgument(0));
        ProrationPaymentRequestDto request = new ProrationPaymentRequestDto();
        request.setPlanCode(TARGET_CODE);
        String key = UUID.randomUUID().toString();
        return service.openProrationCheckout(USER_ID, request, key, "fingerprint")
                .get("amount");
    }

    private void assertRejected(String reason) {
        assertThatThrownBy(() -> service.quoteProration(USER_ID, TARGET_CODE))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getReason()).contains(reason);
                });
    }

    @Test
    @DisplayName("조회한 차액은 남은 일수로 계산한 금액이고 결제창에 뜨는 금액과 같다")
    void quoteMatchesCheckout() {
        subscribedTo(plan("BASIC", 9900L), LocalDateTime.now().plusDays(10).plusHours(1));

        long amount = service.quoteProration(USER_ID, TARGET_CODE).amount();

        assertThat(amount).isEqualTo(1660L); // 하루 차액 166원 × 10일
        assertThat(checkoutAmount()).isEqualTo(amount);
    }

    @Test
    @DisplayName("테스트 결제 금액을 쓰는 환경이면 조회도 그 금액을 준다")
    void quoteUsesTestAmount() {
        ReflectionTestUtils.setField(service, "testAmount", 1L);
        subscribedTo(plan("BASIC", 9900L), LocalDateTime.now().plusDays(10).plusHours(1));

        assertThat(service.quoteProration(USER_ID, TARGET_CODE).amount()).isEqualTo(1L);
        assertThat(checkoutAmount()).isEqualTo(1L);
    }

    @Test
    @DisplayName("조회는 결제를 만들지 않는다")
    void quoteCreatesNothing() {
        subscribedTo(plan("BASIC", 9900L), LocalDateTime.now().plusDays(10));

        service.quoteProration(USER_ID, TARGET_CODE);

        verifyNoInteractions(paymentRepository, paymentGateway, idempotencyKeyRepository);
    }

    @Test
    @DisplayName("남은 기간이 하루 미만이면 금액 대신 이유를 준다")
    void lessThanADayLeft() {
        subscribedTo(plan("BASIC", 9900L), LocalDateTime.now().plusHours(5));

        assertRejected("하루가 되지 않아");
    }

    @Test
    @DisplayName("종료 시각이 지나 갱신 결제를 기다리는 중이면 정기결제 처리 중이라고 알린다")
    void waitingForRenewal() {
        subscribedTo(plan("BASIC", 9900L), LocalDateTime.now().minusMinutes(10));

        assertRejected("정기결제를 처리하는 중");
    }

    @Test
    @DisplayName("이미 같은 요금 이상을 쓰고 있으면 거절한다")
    void notAnUpgrade() {
        subscribedTo(plan("OTHER", 14900L), LocalDateTime.now().plusDays(10));

        assertRejected("업그레이드만");
    }
}
