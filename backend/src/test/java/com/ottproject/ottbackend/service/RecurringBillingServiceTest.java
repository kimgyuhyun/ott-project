package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.Payment;
import com.ottproject.ottbackend.entity.PaymentMethod;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
import com.ottproject.ottbackend.enums.PaymentProvider;
import com.ottproject.ottbackend.enums.PaymentStatus;
import com.ottproject.ottbackend.enums.PlanChangeType;
import com.ottproject.ottbackend.mybatis.MembershipSubscriptionQueryMapper;
import com.ottproject.ottbackend.repository.MembershipSubscriptionRepository;
import com.ottproject.ottbackend.repository.PaymentMethodRepository;
import com.ottproject.ottbackend.repository.PaymentRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * RecurringBillingService.retryBilling 단위 테스트
 *
 * 지키려는 규칙(정기결제 재시도 - RabbitMQ 지연 큐)
 * - 스테일 메시지 가드: 메시지의 attempt 와 구독의 retryCount 가 다르면 건너뛴다
 *   (스윕 배치가 먼저 재시도한 경우 지연 메시지가 뒤늦게 도착해도 중복 청구되면 안 됨)
 * - 이미 복구(ACTIVE)/해지된 구독은 재청구하지 않는다
 * - 실패 시 retryCount 증가 + 다음 지연 메시지 예약, 3회 소진 시 해지 + 안내 메일
 * - 성공 시 구독 연장 + retryCount 리셋
 * - PG 호출 전에 PENDING 을 먼저 기록한다(중복 차단 + 대사 회수 지점)
 * - 승인 여부가 불명이면 던닝을 진행시키지 않는다(다음 시도가 이중 청구가 되므로)
 */
@ExtendWith(MockitoExtension.class)
class RecurringBillingServiceTest {

    @Mock
    private MembershipSubscriptionRepository subscriptionRepository;

    @Mock
    private PaymentMethodRepository paymentMethodRepository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private PaymentGateway paymentGateway;

    @Mock
    private MembershipNotificationService notificationService;

    @Mock
    private MembershipSubscriptionQueryMapper membershipSubscriptionQueryMapper;

    @Mock
    private BillingRetryPublisher billingRetryPublisher;

    @Mock
    private BillingAttemptRecorder attemptRecorder;
    // 목이 아니라 진짜 레지스트리다. 경보 BillingBatchStalled 가 지표 "이름"에 걸려 있어서,
    // 목으로 두면 이름이 바뀌어도 아무 테스트도 깨지지 않는다.
    @Spy
    private MeterRegistry meterRegistry = new SimpleMeterRegistry();

    @InjectMocks
    private RecurringBillingService service;

    private static final long SUB_ID = 10L;
    private static final long PAYMENT_ID = 777L;

    private MembershipSubscription sub;

    @BeforeEach
    void setUp() {
        User user = User.reference(1L);
        MembershipPlan plan = MembershipPlan.createBasicPlan("BASIC", "기본 플랜", new Money(9900L, "KRW"), 1);
        ReflectionTestUtils.setField(plan, "id", 5L); // PK 는 영속화가 채우는 값이라 테스트에서만 주입

        // PAST_DUE + 자동갱신 + 1차 실패 상태(retryCount=1)의 구독
        sub = MembershipSubscription.createSubscription(
                user,
                plan,
                LocalDateTime.now().minusDays(20),
                LocalDateTime.now().plusDays(10));
        ReflectionTestUtils.setField(sub, "id", SUB_ID); // PK 는 영속화가 채우는 값이라 테스트에서만 주입
        sub.recordDeclinedCharge(LocalDateTime.now(), "CARD_DECLINED", "1차 청구 실패"); // → PAST_DUE, retryCount=1
        sub.scheduleNextBillingAt(LocalDateTime.now().minusMinutes(1)); // 청구일이 도래해 배치 대상이다

        // retryBilling 은 단계마다 트랜잭션 경계를 만들려고 자기 자신을 프록시로 호출한다.
        // 단위 테스트에는 프록시가 없으므로 자기 참조를 직접 꽂아준다(트랜잭션은 어차피 no-op).
        ReflectionTestUtils.setField(service, "self", service);

        // 프로덕션에서는 @PostConstruct 가 부르는 자리다. 단위 테스트에는 컨테이너가 없으므로 직접 부른다.
        service.registerBatchGauges();
    }

    /** 배치 생존 게이지의 현재 값. 이름이 바뀌면 여기서 먼저 깨진다(경보 식이 이 이름을 쓴다). */
    private double livenessGauge() {
        return meterRegistry
                .get("billing.batch.last.success.timestamp.seconds")
                .gauge()
                .value();
    }

    /** 마지막 배치의 청구 실패 건수. 경보 BillingItemsFailing 이 이 이름을 쓴다. */
    private double failedItemsGauge() {
        return meterRegistry.get("billing.batch.failed.items").gauge().value();
    }

    /** 마지막 완주 시각을 과거로 되돌린다(배치가 값을 갱신했는지 눈에 보이게 하려고). */
    private long ageLastSuccess() {
        long stale = Instant.now().minus(Duration.ofHours(12)).getEpochSecond();
        ((AtomicLong) ReflectionTestUtils.getField(service, "lastSuccessEpochSeconds")).set(stale);
        return stale;
    }

    // 주의: given(...) 인자 안에서 이 헬퍼를 호출하면 안 된다.
    // 헬퍼 내부의 given(method.getProviderMethodId()) 이 바깥 스터빙과 겹쳐
    // UnfinishedStubbingException 이 난다 → 반드시 변수로 먼저 만들고 스터빙에 넘길 것.
    private PaymentMethod savedCard() {
        PaymentMethod method = mock(PaymentMethod.class);
        given(method.getId()).willReturn(100L);
        given(method.getProviderMethodId()).willReturn("pm_1");
        return method;
    }

    /** PG 호출 전에 선기록되는 PENDING 결제(성공 시 이 행이 SUCCEEDED 로 확정된다) */
    private Payment pendingPayment() {
        return Payment.createPendingPayment(
                sub.getUser(),
                sub.getMembershipPlan(),
                PaymentProvider.IMPORT,
                "rebill_10_20260808_1_100",
                new Money(9900L, "KRW"));
    }

    @Test
    @DisplayName("재청구는 비관적 쓰기 락으로 구독을 선점한다 - MQ 중복 배달 직렬화")
    void retryBillingLocksSubscriptionRow() {
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of());

        service.retryBilling(SUB_ID, 1);

        // 락 없는 findById 로 읽으면 첫 처리 커밋 전 두 번째 메시지가 가드를 통과해 이중 청구된다.
        // 결제수단이 없어도 확정 거절로 결과 확정 단계까지 가므로(#199) 두 단계 모두 락으로 읽는다.
        verify(subscriptionRepository, times(2)).findByIdForUpdate(SUB_ID);
        verify(subscriptionRepository, never()).findById(anyLong());
    }

    @Test
    @DisplayName("락 경합(NOWAIT 실패)은 예외를 올리지 않고 skip - 스윕 배치가 복구한다")
    void lockContentionIsSkippedQuietly() {
        given(subscriptionRepository.findByIdForUpdate(SUB_ID))
                .willThrow(new CannotAcquireLockException("could not obtain lock on row"));

        service.retryBilling(SUB_ID, 1); // 예외가 새어나가면 컨슈머가 ERROR 로 남긴다

        verifyNoInteractions(paymentMethodRepository, paymentGateway); // 청구 시도 자체가 없어야 한다
    }

    @Test
    @DisplayName("구독이 없으면 조용히 종료 - 청구 시도 없음")
    void missingSubscriptionIsSkipped() {
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.empty());

        service.retryBilling(SUB_ID, 1);

        verifyNoInteractions(paymentMethodRepository, paymentGateway);
    }

    @Test
    @DisplayName("이미 복구된(ACTIVE) 구독은 재청구하지 않는다")
    void recoveredSubscriptionIsSkipped() {
        sub.renewUntil(sub.getEndAt(), LocalDateTime.now()); // 다른 경로가 이미 복구시킴 → ACTIVE
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));

        service.retryBilling(SUB_ID, 1);

        verifyNoInteractions(paymentMethodRepository, paymentGateway);
    }

    @Test
    @DisplayName("사용자가 해지한(PAST_DUE + 자동갱신 off) 구독은 대기 큐에 남은 재시도 메시지로 청구하지 않는다")
    void pastDueCanceledByUserIsSkipped() {
        sub.scheduleCancellationAtPeriodEnd(); // 재시도 대기 중 사용자 해지 → 상태는 PAST_DUE, autoRenew=false
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));

        service.retryBilling(SUB_ID, 1); // 해지 전에 예약돼 있던 1차 재시도 메시지(attempt=retryCount 라 스테일 가드는 통과)

        verifyNoInteractions(paymentMethodRepository, paymentGateway, attemptRecorder);
    }

    @Test
    @DisplayName("should skip the payment gateway when a queued retry arrives for a canceled past-due subscription")
    void canceledPastDueSubscriptionIsSkipped() {
        sub.applyImmediateCancellation(LocalDateTime.now());
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.CANCELED);
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));

        service.retryBilling(SUB_ID, 1);

        verify(subscriptionRepository).findByIdForUpdate(SUB_ID);
        verifyNoInteractions(paymentMethodRepository, paymentGateway, attemptRecorder);
    }

    @Test
    @DisplayName("스테일 메시지(attempt ≠ retryCount)는 건너뛴다 - 중복 청구 방지")
    void staleRetryMessageIsSkipped() {
        sub.recordDeclinedCharge(LocalDateTime.now(), "CARD_DECLINED", "2차 실패"); // 스윕이 먼저 재시도해서 카운트가 이미 올라감(=2)
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));

        service.retryBilling(SUB_ID, 1); // 뒤늦게 도착한 1차 재시도 메시지

        verifyNoInteractions(paymentMethodRepository, paymentGateway);
    }

    @Test
    @DisplayName("청구 실패(2차) - retryCount 증가 + 다음 지연 재시도 예약")
    void failedChargeSchedulesNextRetry() {
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        PaymentMethod card = savedCard(); // given 밖에서 먼저 생성(중첩 스터빙 방지)
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(card));
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class)))
                .willReturn(PAYMENT_ID);
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .willThrow(new PaymentGateway.ChargeException(
                        PaymentGateway.FailureType.SOFT_DECLINE, "CARD_DECLINED", "카드 승인 거절"));
        LocalDateTime before = LocalDateTime.now();

        service.retryBilling(SUB_ID, 1);

        assertThat(sub.getRetryCount()).isEqualTo(2);
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.PAST_DUE);
        assertThat(sub.getLastErrorCode()).isEqualTo("CARD_DECLINED");
        verify(billingRetryPublisher).scheduleRetry(SUB_ID, 2);
        // 발행은 커밋 뒤에 일어나 그 결과를 여기서 알 수 없다. 그래서 스윕 안전망은 발행 결과와 상관없이 +3일이다
        assertThat(sub.getNextBillingAt()).isAfterOrEqualTo(before.plusDays(3));
        verify(attemptRecorder).markAttemptFailed(eq(PAYMENT_ID), any(LocalDateTime.class)); // 확정 실패는 닫는다
    }

    @Test
    @DisplayName("3회 소진 - 구독 해지 + 자동갱신 중단 + 안내 메일, 더 이상 재시도 예약 없음")
    void thirdFailureCancelsAndNotifies() {
        sub.recordDeclinedCharge(LocalDateTime.now(), "CARD_DECLINED", "2차 실패"); // retryCount=2, 이번이 3번째 시도
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        PaymentMethod card = savedCard(); // given 밖에서 먼저 생성(중첩 스터빙 방지)
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(card));
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class)))
                .willReturn(PAYMENT_ID);
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .willThrow(new PaymentGateway.ChargeException(
                        PaymentGateway.FailureType.HARD_DECLINE, "CARD_EXPIRED", "카드 만료"));

        service.retryBilling(SUB_ID, 2);

        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.CANCELED);
        assertThat(sub.isAutoRenew()).isFalse();
        verify(notificationService).sendCanceledDueToDunning(sub.getUser(), sub);
        verify(billingRetryPublisher, never()).scheduleRetry(anyLong(), anyInt());
    }

    @Test
    @DisplayName("청구 성공 - 선기록한 PENDING 확정 + 구독 연장(만료일+1개월) + retryCount 리셋")
    void successfulChargeExtendsSubscription() {
        LocalDateTime originalEnd = sub.getEndAt();
        PaymentGateway.ChargeResult cr = new PaymentGateway.ChargeResult();
        cr.providerPaymentId = "imp_retry_1";
        cr.paidAt = LocalDateTime.now();
        cr.receiptUrl = "https://receipt.example/1";
        Payment pending = pendingPayment();
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        PaymentMethod card = savedCard(); // given 밖에서 먼저 생성(중첩 스터빙 방지)
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(card));
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class)))
                .willReturn(PAYMENT_ID);
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .willReturn(cr);
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(pending));

        service.retryBilling(SUB_ID, 1);

        // 만료 전 성공: 남은 기간을 깎지 않고 기존 만료일에서 1개월 연장돼야 한다
        assertThat(sub.getEndAt()).isEqualTo(originalEnd.plusMonths(1));
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        assertThat(sub.getRetryCount()).isZero();
        // 새 결제 행을 만드는 게 아니라, 선기록해둔 PENDING 을 확정한다
        assertThat(pending.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(pending.getProviderPaymentId()).isEqualTo("imp_retry_1");
        verify(paymentRepository).save(pending);
    }

    @Test
    @DisplayName("PENDING 은 PG 호출 전에 기록된다 - 응답을 못 받아도 대사가 주울 대상이 남는다")
    void pendingIsRecordedBeforeCallingGateway() {
        PaymentGateway.ChargeResult cr = new PaymentGateway.ChargeResult();
        cr.providerPaymentId = "imp_order_1";
        cr.paidAt = LocalDateTime.now();
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        PaymentMethod card = savedCard();
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(card));
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class)))
                .willReturn(PAYMENT_ID);
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .willReturn(cr);
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(pendingPayment()));

        service.retryBilling(SUB_ID, 1);

        InOrder order = inOrder(attemptRecorder, paymentGateway);
        order.verify(attemptRecorder).openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class));
        order.verify(paymentGateway)
                .chargeWithSavedMethod(anyString(), anyString(), anyString(), anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("중복 배달 - merchant_uid 선점(유니크 제약)이면 PG 를 호출하지 않고 상태도 그대로")
    void duplicateDeliveryIsBlockedBeforeCharging() {
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        // 삽입 단계에서 막히므로 결제수단 토큰(providerMethodId)은 읽히지도 않는다
        PaymentMethod card = mock(PaymentMethod.class);
        given(card.getId()).willReturn(100L);
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(card));
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class)))
                .willThrow(new DataIntegrityViolationException("ux_payments_merchant_uid"));
        given(attemptRecorder.isClosedWithoutPayment(anyString())).willReturn(false); // 아직 진행 중인 시도

        service.retryBilling(SUB_ID, 1);

        // 이게 이중 청구를 막는 1차 방어선이다 — 첫 트랜잭션 커밋 전이어도 삽입이 먼저 막힌다
        verifyNoInteractions(paymentGateway);
        assertThat(sub.getRetryCount()).isEqualTo(1); // 던닝 상태를 건드리면 안 된다
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.PAST_DUE);
        verifyNoInteractions(billingRetryPublisher);
    }

    @Test
    @DisplayName("이미 거절된 수단으로 재진입 - 중복으로 막지 말고 다음 수단으로 이어간다")
    void resumesWithNextMethodWhenPreviousAttemptAlreadyDeclined() {
        // 직전 실행이 1번 수단으로 시도했다 거절당한 뒤 끊긴 상황(롤링 배포 중 재배달 등).
        // 여기서 DUPLICATE 로 중단하면 스윕이 몇 번을 돌아도 같은 지점에서 멈춰 구독이 고착된다.
        PaymentMethod primary = mock(PaymentMethod.class);
        given(primary.getId()).willReturn(100L);
        PaymentMethod backup = mock(PaymentMethod.class);
        given(backup.getId()).willReturn(200L);
        given(backup.getProviderMethodId()).willReturn("pm_backup");
        PaymentGateway.ChargeResult cr = new PaymentGateway.ChargeResult();
        cr.providerPaymentId = "imp_resumed_1";
        cr.paidAt = LocalDateTime.now();

        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(primary, backup));
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), eq(100L), anyString(), any(Money.class)))
                .willThrow(new DataIntegrityViolationException("ux_payments_merchant_uid"));
        given(attemptRecorder.isClosedWithoutPayment(anyString())).willReturn(true); // 이미 FAILED 로 닫힌 시도
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), eq(200L), anyString(), any(Money.class)))
                .willReturn(PAYMENT_ID);
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), eq("pm_backup"), anyString(), anyLong(), anyString(), anyString()))
                .willReturn(cr);
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(pendingPayment()));

        service.retryBilling(SUB_ID, 1);

        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        assertThat(sub.getRetryCount()).isZero();
    }

    @Test
    @DisplayName("승인 여부 불명(타임아웃) - 던닝을 진행시키지 않고 PENDING 을 남겨 대사에 맡긴다")
    void ambiguousChargeDoesNotAdvanceDunning() {
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        PaymentMethod card = savedCard();
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(card));
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class)))
                .willReturn(PAYMENT_ID);
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .willThrow(new PaymentGateway.ChargeException(
                        PaymentGateway.FailureType.AMBIGUOUS, "NO_RESPONSE", "재청구 응답 확인 불가"));

        service.retryBilling(SUB_ID, 1);

        // retryCount 를 올리면 다음 시도가 새 merchant_uid 로 또 청구된다 - 실제 이중 청구 시나리오
        assertThat(sub.getRetryCount()).isEqualTo(1);
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.PAST_DUE);
        verifyNoInteractions(billingRetryPublisher);
        // PENDING 을 닫지 않아야 대사 배치가 아임포트에 물어보고 확정할 수 있다
        verify(attemptRecorder, never()).markAttemptFailed(anyLong(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("1순위 결제수단 실패 시 다음 수단으로 폴백해 성공한다 - 수단별로 다른 merchant_uid")
    void fallsBackToSecondPaymentMethod() {
        PaymentMethod primary = mock(PaymentMethod.class);
        given(primary.getId()).willReturn(100L);
        given(primary.getProviderMethodId()).willReturn("pm_primary");
        PaymentMethod backup = mock(PaymentMethod.class);
        given(backup.getId()).willReturn(200L);
        given(backup.getProviderMethodId()).willReturn("pm_backup");
        PaymentGateway.ChargeResult cr = new PaymentGateway.ChargeResult();
        cr.providerPaymentId = "imp_backup_1";
        cr.paidAt = LocalDateTime.now();

        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(primary, backup)); // 기본 → 보조 순서
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class)))
                .willReturn(PAYMENT_ID);
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), eq("pm_primary"), anyString(), anyLong(), anyString(), anyString()))
                .willThrow(new PaymentGateway.ChargeException(
                        PaymentGateway.FailureType.SOFT_DECLINE, "LIMIT_EXCEEDED", "한도 초과"));
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), eq("pm_backup"), anyString(), anyLong(), anyString(), anyString()))
                .willReturn(cr);
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(pendingPayment()));

        service.retryBilling(SUB_ID, 1);

        // 보조 수단으로 결제됐으므로 구독은 정상 복구되고 재시도는 예약되지 않아야 한다
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        assertThat(sub.getRetryCount()).isZero();
        verifyNoInteractions(billingRetryPublisher);
        // 아임포트는 실패한 시도에도 merchant_uid 를 소진시킨다. 수단마다 값이 달라야 폴백이 산다.
        verify(attemptRecorder).openAttempt(anyLong(), anyLong(), eq(100L), anyString(), any(Money.class));
        verify(attemptRecorder).openAttempt(anyLong(), anyLong(), eq(200L), anyString(), any(Money.class));
    }

    @Test
    @DisplayName("결제수단이 없으면 카드 거절과 같이 재시도 횟수를 올리고 다음 재시도를 예약한다(#199)")
    void noPaymentMethodCountsAsDeclined() {
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of());

        service.retryBilling(SUB_ID, 1);

        // 예전에는 카운트도 다음 청구일도 그대로 둬서 30분마다 다시 뽑히고 해지에 닿지 않았다
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.PAST_DUE);
        assertThat(sub.getRetryCount()).isEqualTo(2);
        assertThat(sub.getLastErrorCode()).isEqualTo("NO_PAYMENT_METHOD");
        verify(billingRetryPublisher).scheduleRetry(SUB_ID, 2);
        verifyNoInteractions(paymentGateway); // 부를 수단이 없으니 PG 호출도 없다
    }

    @Test
    @DisplayName("대사 확정(paid) - 새 구독을 만들지 않고 원래 구독을 연장한다")
    void reconcileRebillExtendsOriginalSubscription() {
        LocalDateTime originalEnd = sub.getEndAt();
        Payment pending = pendingPayment();
        PaymentGateway.ReconcileResult r = new PaymentGateway.ReconcileResult();
        r.found = true;
        r.status = PaymentGateway.ReconcileStatus.PAID;
        r.providerPaymentId = "imp_reconciled_1";
        r.amount = 9900L;
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));

        ReconcileOutcome resolved = service.reconcileRebillPayment(pending, r, LocalDateTime.now());

        assertThat(resolved).isEqualTo(ReconcileOutcome.SETTLED);
        assertThat(pending.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        // 체크아웃 경로(markSucceededAndProvision)를 태웠다면 여기서 새 구독이 생기고
        // 이 구독은 PAST_DUE 인 채로 던닝을 계속 돌았을 것이다
        assertThat(sub.getEndAt()).isEqualTo(originalEnd.plusMonths(1));
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        assertThat(sub.getRetryCount()).isZero();
    }

    @Test
    @DisplayName("대사 확정 - 금액이 다르면 확정하지 않고 판정 불가로 올린다")
    void reconcileRebillRejectsAmountMismatch() {
        Payment pending = pendingPayment();
        PaymentGateway.ReconcileResult r = new PaymentGateway.ReconcileResult();
        r.found = true;
        r.status = PaymentGateway.ReconcileStatus.PAID;
        r.providerPaymentId = "imp_reconciled_2";
        r.amount = 100L; // 기대 9900원과 불일치

        ReconcileOutcome resolved = service.reconcileRebillPayment(pending, r, LocalDateTime.now());

        assertThat(resolved).isEqualTo(ReconcileOutcome.INCONCLUSIVE);
        assertThat(pending.getStatus()).isEqualTo(PaymentStatus.PENDING);
        verifyNoInteractions(subscriptionRepository);
    }

    @Test
    @DisplayName("대사 확정 - 결제사 상태를 판독할 수 없으면 판정 불가, ready 는 정상 미결이다")
    void reconcileRebillUnknownIsInconclusiveButReadyIsUnsettled() {
        Payment pending = pendingPayment();
        PaymentGateway.ReconcileResult unknown = new PaymentGateway.ReconcileResult();
        unknown.found = true;
        unknown.status = PaymentGateway.ReconcileStatus.UNKNOWN;
        PaymentGateway.ReconcileResult ready = new PaymentGateway.ReconcileResult();
        ready.found = true;
        ready.status = PaymentGateway.ReconcileStatus.READY;

        assertThat(service.reconcileRebillPayment(pending, unknown, LocalDateTime.now()))
                .isEqualTo(ReconcileOutcome.INCONCLUSIVE);
        assertThat(service.reconcileRebillPayment(pending, ready, LocalDateTime.now()))
                .isEqualTo(ReconcileOutcome.UNSETTLED);
        assertThat(pending.getStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    // ===== 배치 생존 신호 =====
    //
    // 이 지표 하나가 경보 BillingBatchStalled 의 전부다. 배치는 사람이 부르지 않는 매출 경로라
    // 조용히 멈춰도 화면에 아무 변화가 없다. 갱신 조건이 틀리면 경보는 영원히 울리지 않거나
    // 영원히 울린다 — 둘 다 감시가 없는 것과 같다.

    @Test
    @DisplayName("배치가 완주하면 마지막 완주 시각이 갱신된다")
    void completedBatchAdvancesLivenessGauge() {
        long stale = ageLastSuccess();
        given(membershipSubscriptionQueryMapper.findSubscriptionsWithScheduledPlanChanges(anyList(), any()))
                .willReturn(List.of());
        given(membershipSubscriptionQueryMapper.findSubscriptionsForBilling(anyList(), any()))
                .willReturn(List.of());

        service.runRecurringBilling();

        assertThat(livenessGauge()).isGreaterThan(stale);
    }

    @Test
    @DisplayName("should skip a sweep candidate canceled before the subscription is reloaded")
    void sweepSkipsCandidateCanceledBeforeReload() {
        sub.applyImmediateCancellation(LocalDateTime.now());
        given(membershipSubscriptionQueryMapper.findSubscriptionsForBilling(anyList(), any()))
                .willReturn(List.of(mapperShapedSubscription(SUB_ID)));
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));

        service.runRecurringBilling();

        verify(subscriptionRepository).findByIdForUpdate(SUB_ID);
        verifyNoInteractions(paymentMethodRepository, attemptRecorder, paymentGateway);
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.CANCELED);
    }

    @Test
    @DisplayName("should preserve cancellation when an in-flight charge is declined")
    void declinedChargePreservesCancellation() {
        LocalDateTime now = LocalDateTime.now();
        sub.applyImmediateCancellation(now.minusSeconds(1));
        LocalDateTime nextBillingAt = sub.getNextBillingAt();
        int retryCount = sub.getRetryCount();
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));

        service.finishCharge(SUB_ID, RecurringBillingService.ChargeOutcome.declined("CARD_DECLINED", "거절"), now);

        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.CANCELED);
        assertThat(sub.getNextBillingAt()).isEqualTo(nextBillingAt);
        assertThat(sub.getRetryCount()).isEqualTo(retryCount);
        verifyNoInteractions(billingRetryPublisher, notificationService);
    }

    @Test
    @DisplayName("should retain the paid period and schedule cancellation when an in-flight charge succeeds")
    void successfulChargeExtendsCanceledSubscriptionWithoutRenewal() {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime originalEnd = sub.getEndAt();
        sub.applyImmediateCancellation(now.minusSeconds(1));
        Payment payment = pendingPayment();
        var charge = new PaymentGateway.ChargeResult();
        charge.providerPaymentId = "imp_canceled";
        charge.paidAt = now;
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(payment));

        service.finishCharge(SUB_ID, RecurringBillingService.ChargeOutcome.charged(PAYMENT_ID, charge), now);

        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        assertThat(sub.getEndAt()).isEqualTo(originalEnd.plusMonths(1));
        assertThat(sub.isAutoRenew()).isFalse();
        assertThat(sub.isCancelAtPeriodEnd()).isTrue();
    }

    @Test
    @DisplayName("스윕 배치는 매퍼가 준 객체가 아니라 JPA 로 다시 읽은 구독을 청구한다")
    void sweepBillsSubscriptionReloadedThroughJpa() {
        long stale = ageLastSuccess();
        PaymentGateway.ChargeResult cr = new PaymentGateway.ChargeResult();
        cr.providerPaymentId = "imp_sweep_1";
        cr.paidAt = LocalDateTime.now();
        LocalDateTime originalEnd = sub.getEndAt();

        given(membershipSubscriptionQueryMapper.findSubscriptionsWithScheduledPlanChanges(anyList(), any()))
                .willReturn(List.of());
        given(membershipSubscriptionQueryMapper.findSubscriptionsForBilling(anyList(), any()))
                .willReturn(List.of(mapperShapedSubscription(SUB_ID))); // 매퍼가 실제로 돌려주는 모양
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub)); // 1·3단계
        PaymentMethod card = savedCard();
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(card));
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class)))
                .willReturn(PAYMENT_ID);
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .willReturn(cr);
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(pendingPayment()));

        service.runRecurringBilling();

        // 매퍼 객체를 그대로 청구하면 플랜 가격을 읽는 순간 NPE 로 배치 전체가 죽는다(경보 BillingBatchStalled)
        ArgumentCaptor<Money> charged = ArgumentCaptor.forClass(Money.class);
        verify(attemptRecorder).openAttempt(anyLong(), anyLong(), anyLong(), anyString(), charged.capture());
        assertThat(charged.getValue().getAmount()).isEqualTo(9900L); // 플랜에서 읽은 청구 금액
        // 상태 전이도 관리 엔티티에서 일어나야 저장된다(매퍼 객체는 변경 감지 대상이 아니다)
        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE);
        assertThat(sub.getEndAt()).isEqualTo(originalEnd.plusMonths(1));
        assertThat(livenessGauge()).isGreaterThan(stale);
        assertThat(failedItemsGauge()).isZero();
    }

    @Test
    @DisplayName("구독 한 건이 터져도 나머지는 청구된다 - 대신 실패 건수를 지표로 내보낸다")
    void oneBrokenSubscriptionDoesNotBlockTheRest() {
        long stale = ageLastSuccess();
        long brokenId = 11L;
        PaymentGateway.ChargeResult cr = new PaymentGateway.ChargeResult();
        cr.providerPaymentId = "imp_sweep_2";
        cr.paidAt = LocalDateTime.now();

        given(membershipSubscriptionQueryMapper.findSubscriptionsWithScheduledPlanChanges(anyList(), any()))
                .willReturn(List.of());
        given(membershipSubscriptionQueryMapper.findSubscriptionsForBilling(anyList(), any()))
                .willReturn(List.of(mapperShapedSubscription(brokenId), mapperShapedSubscription(SUB_ID)));
        // 앞 건이 터진다. 배치 전체가 한 트랜잭션이던 시절에는 여기서 뒤 구독이 전부 날아갔다.
        given(subscriptionRepository.findByIdForUpdate(brokenId))
                .willThrow(new DataAccessResourceFailureException("connection reset"));
        given(subscriptionRepository.findByIdForUpdate(SUB_ID)).willReturn(Optional.of(sub));
        PaymentMethod card = savedCard();
        given(paymentMethodRepository.findByUser_IdAndDeletedAtIsNullOrderByIsDefaultDescPriorityAsc(1L))
                .willReturn(List.of(card));
        given(attemptRecorder.openAttempt(anyLong(), anyLong(), anyLong(), anyString(), any(Money.class)))
                .willReturn(PAYMENT_ID);
        given(paymentGateway.chargeWithSavedMethod(
                        anyString(), anyString(), anyString(), anyLong(), anyString(), anyString()))
                .willReturn(cr);
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(pendingPayment()));

        service.runRecurringBilling();

        assertThat(sub.getStatus()).isEqualTo(MembershipSubscriptionStatus.ACTIVE); // 뒤 구독은 청구됐다
        assertThat(livenessGauge()).isGreaterThan(stale); // 배치는 완주했고
        assertThat(failedItemsGauge()).isEqualTo(1.0); // 실패는 이 지표로만 보인다 - 없으면 조용히 묻힌다
    }

    @Test
    @DisplayName("스윕이 구독 락 경합에서 지면 청구하지 않고 넘어간다 - 실패 건수에 세지 않는다")
    void sweepSkipsContendedSubscription() {
        given(membershipSubscriptionQueryMapper.findSubscriptionsWithScheduledPlanChanges(anyList(), any()))
                .willReturn(List.of());
        given(membershipSubscriptionQueryMapper.findSubscriptionsForBilling(anyList(), any()))
                .willReturn(List.of(mapperShapedSubscription(SUB_ID)));
        given(subscriptionRepository.findByIdForUpdate(SUB_ID))
                .willThrow(new CannotAcquireLockException("could not obtain lock on row"));

        service.runRecurringBilling();

        verifyNoInteractions(paymentMethodRepository, paymentGateway);
        assertThat(failedItemsGauge()).isZero();
    }

    /**
     * 매퍼 resultMap 이 실제로 채우는 범위를 재현한다 — 연관 엔티티는 id 뿐이고 가격·주기는 비어 있다.
     * 대상 선별에는 충분하지만 이 객체로 청구하면 안 된다는 것이 위 테스트의 요지다.
     */
    private MembershipSubscription mapperShapedSubscription(long subscriptionId) {
        MembershipPlan idOnlyPlan = MembershipPlan.createBasicPlan("BASIC", "기본 플랜", new Money(9900L, "KRW"), 1);
        ReflectionTestUtils.setField(idOnlyPlan, "id", 5L);
        ReflectionTestUtils.setField(idOnlyPlan, "price", null); // resultMap 에 없는 컬럼
        ReflectionTestUtils.setField(idOnlyPlan, "periodMonths", null); // resultMap 에 없는 컬럼

        MembershipSubscription mapped = MembershipSubscription.createSubscription(
                User.reference(1L), idOnlyPlan, sub.getStartAt(), sub.getEndAt());
        ReflectionTestUtils.setField(mapped, "id", subscriptionId);
        return mapped;
    }

    // ===== 예약된 플랜 변경 =====
    //
    // 여기서 매퍼 객체를 그대로 쓰면 청구 경로처럼 요란하게 죽지 않는다. 알림 서비스가 수신자 없으면
    // 조용히 return 하도록 돼 있어서, 예외도 로그도 경보도 없이 안내 메일만 안 나간다.
    // 그래서 "보냈다"가 아니라 "누구에게 보냈는가"를 확인한다.

    @Test
    @DisplayName("플랜 변경 안내는 매퍼 객체가 아니라 JPA 로 다시 읽은 수신자에게 나간다")
    void planChangeNotificationGoesToReloadedRecipient() {
        MembershipSubscription managed = subscriptionWithScheduledPlanChange();
        given(membershipSubscriptionQueryMapper.findSubscriptionsWithScheduledPlanChanges(anyList(), any()))
                .willReturn(List.of(mapperShapedPlanChange())); // user 는 id 뿐이라 이메일이 비어 있다
        given(subscriptionRepository.findWithUserAndNextPlanById(SUB_ID)).willReturn(Optional.of(managed));
        given(membershipSubscriptionQueryMapper.findSubscriptionsForBilling(anyList(), any()))
                .willReturn(List.of());

        service.runRecurringBilling();

        ArgumentCaptor<User> recipient = ArgumentCaptor.forClass(User.class);
        ArgumentCaptor<MembershipPlan> newPlan = ArgumentCaptor.forClass(MembershipPlan.class);
        verify(notificationService).sendPlanChangeNotification(recipient.capture(), any(), newPlan.capture());
        // 매퍼 객체를 넘기면 여기가 null 이고, 알림 서비스는 그대로 조용히 return 한다
        assertThat(recipient.getValue().getEmail()).isEqualTo("plan-change@example.com");
        // 본문이 새 플랜의 가격을 읽는다 - 매퍼의 nextPlan 은 id 뿐이라 이 값도 비어 있다
        assertThat(newPlan.getValue().getPrice().getAmount()).isEqualTo(14900L);
    }

    @Test
    @DisplayName("플랜 변경은 관리 엔티티에 적용되고 예약은 해제된다 - 매퍼 객체에 적용하면 저장되지 않는다")
    void planChangeIsAppliedToManagedEntity() {
        MembershipSubscription managed = subscriptionWithScheduledPlanChange();
        given(membershipSubscriptionQueryMapper.findSubscriptionsWithScheduledPlanChanges(anyList(), any()))
                .willReturn(List.of(mapperShapedPlanChange()));
        given(subscriptionRepository.findWithUserAndNextPlanById(SUB_ID)).willReturn(Optional.of(managed));
        given(membershipSubscriptionQueryMapper.findSubscriptionsForBilling(anyList(), any()))
                .willReturn(List.of());

        service.runRecurringBilling();

        assertThat(managed.getMembershipPlan().getName()).isEqualTo("PREMIUM");
        assertThat(managed.getNextPlan()).isNull(); // 예약이 남으면 다음 배치가 같은 변경을 또 적용한다
    }

    @Test
    @DisplayName("대상 조회 이후 예약이 사라졌으면 건너뛴다 - 안내 메일도 나가지 않는다")
    void planChangeSkippedWhenReservationIsGone() {
        given(membershipSubscriptionQueryMapper.findSubscriptionsWithScheduledPlanChanges(anyList(), any()))
                .willReturn(List.of(mapperShapedPlanChange()));
        // 다른 경로가 먼저 적용해 next_plan_id 가 비었다 → fetch join 이 결과를 돌려주지 않는다
        given(subscriptionRepository.findWithUserAndNextPlanById(SUB_ID)).willReturn(Optional.empty());
        given(membershipSubscriptionQueryMapper.findSubscriptionsForBilling(anyList(), any()))
                .willReturn(List.of());

        service.runRecurringBilling();

        verifyNoInteractions(notificationService);
    }

    /**
     * findSubscriptionsWithScheduledPlanChanges 가 돌려주는 모양.
     * mapperShapedSubscription 과 달리 nextPlan 이 반드시 있다(그 쿼리가 next_plan_id IS NOT NULL 로
     * 거른다). 단 id 만 채워져 있어서 이 객체로 안내 메일을 보내면 수신자도 가격도 비어 있다.
     */
    private MembershipSubscription mapperShapedPlanChange() {
        MembershipSubscription mapped = mapperShapedSubscription(SUB_ID);
        MembershipPlan idOnlyNextPlan =
                MembershipPlan.createBasicPlan("PREMIUM", "프리미엄 플랜", new Money(14900L, "KRW"), 1);
        ReflectionTestUtils.setField(idOnlyNextPlan, "id", 6L);
        ReflectionTestUtils.setField(idOnlyNextPlan, "name", null); // resultMap 에 없는 컬럼
        ReflectionTestUtils.setField(idOnlyNextPlan, "price", null); // resultMap 에 없는 컬럼
        mapped.schedulePlanChange(idOnlyNextPlan, LocalDateTime.now(), PlanChangeType.UPGRADE);
        return mapped;
    }

    /** fetch join 조회가 돌려주는 모양 — 수신자 이메일과 새 플랜 가격이 실제로 채워져 있다. */
    private MembershipSubscription subscriptionWithScheduledPlanChange() {
        User user = User.createLocalUser("plan-change@example.com", "pw", "홍길동");
        ReflectionTestUtils.setField(user, "id", 1L); // PK 는 영속화가 채우는 값이라 테스트에서만 주입

        MembershipPlan current = MembershipPlan.createBasicPlan("BASIC", "기본 플랜", new Money(9900L, "KRW"), 1);
        ReflectionTestUtils.setField(current, "id", 5L);
        MembershipPlan next = MembershipPlan.createBasicPlan("PREMIUM", "프리미엄 플랜", new Money(14900L, "KRW"), 1);
        ReflectionTestUtils.setField(next, "id", 6L);

        MembershipSubscription managed = MembershipSubscription.createSubscription(
                user,
                current,
                LocalDateTime.now().minusDays(20),
                LocalDateTime.now().plusDays(10));
        ReflectionTestUtils.setField(managed, "id", SUB_ID);
        managed.schedulePlanChange(next, LocalDateTime.now(), PlanChangeType.UPGRADE);
        managed.scheduleNextBillingAt(LocalDateTime.now().minusMinutes(1)); // 청구일이 도래해 적용 대상이다
        return managed;
    }

    @Test
    @DisplayName("배치가 예외로 죽으면 완주 시각을 갱신하지 않는다 - 이걸 갱신하면 경보가 영원히 안 울린다")
    void failedBatchLeavesLivenessGaugeStale() {
        long stale = ageLastSuccess();
        // 플랜 변경 조회는 청구 루프보다 먼저다. 여기서 던지면 아무도 청구되지 않은 채 배치가 죽는다
        given(membershipSubscriptionQueryMapper.findSubscriptionsWithScheduledPlanChanges(anyList(), any()))
                .willThrow(new DataAccessResourceFailureException("connection reset"));

        assertThatThrownBy(() -> service.runRecurringBilling()).isInstanceOf(DataAccessResourceFailureException.class);

        assertThat(livenessGauge()).isEqualTo(stale);
    }
}
