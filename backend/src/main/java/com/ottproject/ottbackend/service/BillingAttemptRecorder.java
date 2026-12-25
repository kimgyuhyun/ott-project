package com.ottproject.ottbackend.service;

import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.Money;
import com.ottproject.ottbackend.entity.Payment;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
import com.ottproject.ottbackend.enums.PaymentProvider;
import com.ottproject.ottbackend.enums.PaymentStatus;
import com.ottproject.ottbackend.mybatis.PaymentQueryMapper;
import com.ottproject.ottbackend.repository.MembershipSubscriptionRepository;
import com.ottproject.ottbackend.repository.PaymentMethodRepository;
import com.ottproject.ottbackend.repository.PaymentRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import com.ottproject.ottbackend.service.RecurringBillingService.ChargePlan;
import java.time.LocalDateTime;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * BillingAttemptRecorder
 *
 * 큰 흐름
 * - 재청구 시도를 PG 호출 "전에" PENDING Payment 로 남긴다. 하나의 행이 두 가지 역할을 한다.
 *   1) 중복 차단: 같은 시도는 같은 merchant_uid 라서 유니크 제약이 두 번째 삽입을 떨어뜨린다.
 *      이게 이중 청구를 막는 1차 방어선이다(비관적 락은 우리 DB 안의 동시성만 막는다).
 *   2) 회수 지점: 호출이 타임아웃 나거나 프로세스가 중간에 죽어도 PENDING 이 남아,
 *      PaymentReconciliationService 가 merchant_uid 로 아임포트에 역조회해 확정/실패로 정리한다. 아임포트에 기록이 없으면
 *      청구된 적이 없으므로 행을 지우고, 다음 배치가 같은 merchant_uid 로 다시 청구한다.
 *      이전에는 청구 성공 후에야 Payment 를 만들어서, 실패하면 대사가 주울 대상 자체가 없었다.
 *
 * REQUIRES_NEW 인 이유
 * - 바깥 트랜잭션에 묶이면 롤백 시 흔적이 사라져 위 두 역할 다 무의미해진다. 먼저 커밋돼야 한다.
 * - openAttempt 는 구독 행을 잠그므로 구독을 잠근 트랜잭션 안에서 부르지 않는다. 안쪽이 바깥의 락을 기다리게 된다.
 *
 * 메서드 개요
 * - openAttempt: 청구 금액 확정 + 청구 시도 시작 기록(PENDING 삽입, 중복이면 예외)
 * - markAttemptFailed: 확정 실패로 닫기
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BillingAttemptRecorder {

    private final PaymentRepository paymentRepository;
    private final UserRepository userRepository;
    private final MembershipSubscriptionRepository subscriptionRepository;
    private final PaymentMethodRepository paymentMethodRepository;
    private final PaymentQueryMapper paymentQueryMapper; // 선점된 merchant_uid 의 정체 확인용 조회

    /**
     * 청구 금액 확정 + 청구 시도 시작 기록
     * - 구독 행을 잠근 채 지금 플랜으로 금액을 정하고 같은 트랜잭션에서 PENDING 을 남긴다. 나누면 그 사이에 차액 환불이
     *   플랜을 낮춰, 올린 요금을 내고 낮은 플랜을 받는다. 환불도 구독 행을 잠그므로, 환불이 먼저면 여기서 낮아진 요금을
     *   읽고, 여기가 먼저면 환불이 이 PENDING 을 보고 플랜을 유지한다.
     * - 계획을 세운 뒤 해지했거나 직접 결제한 구독은 청구하지 않는다.
     * - 결제 행을 넣으면 외래 키 검사가 사용자 행도 잠근다. 다른 경로와 같은 순서(users → subscriptions)로 먼저 잠근다.
     * - 같은 merchant_uid 가 이미 있으면 DataIntegrityViolationException 이 난다. 호출자는 이걸
     *   "중복 배달"로 해석하고 청구를 중단해야 한다.
     * @return 남긴 PENDING 결제와 청구할 금액, 계획한 청구가 더는 유효하지 않으면 빈 값
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<OpenedAttempt> openAttempt(ChargePlan plan, Long paymentMethodId, String merchantUid) {
        userRepository.limitLockWait("5s");
        userRepository.findByIdForUpdate(plan.userId());
        MembershipSubscription sub = subscriptionRepository
                .findByIdForUpdateWaiting(plan.subscriptionId())
                .filter(current -> isStillDue(current, plan))
                .orElse(null);
        if (sub == null) {
            return Optional.empty();
        }
        Money price = new Money(sub.getMembershipPlan().getPrice().getAmount(), "KRW"); // 월 요금
        Payment payment = Payment.createPendingPayment(
                sub.getUser(), sub.getMembershipPlan(), PaymentProvider.IMPORT, merchantUid, price);
        payment.attachPaymentMethod(paymentMethodRepository.getReferenceById(paymentMethodId));
        payment.describeAs("OTT 멤버십 정기결제");
        paymentRepository.saveAndFlush(payment); // 제약 위반을 커밋까지 미루지 않고 여기서 드러낸다
        return Optional.of(new OpenedAttempt(payment.getId(), price.getAmount()));
    }

    /** 계획을 세울 때의 청구 주기와 시도 그대로인가. 해지·재결제·다른 재시도가 끼어들면 셋 중 하나가 달라진다. */
    private static boolean isStillDue(MembershipSubscription sub, ChargePlan plan) {
        return (sub.getStatus() == MembershipSubscriptionStatus.ACTIVE
                        || sub.getStatus() == MembershipSubscriptionStatus.PAST_DUE)
                && sub.isAutoRenew()
                && !sub.isCancelAtPeriodEnd()
                && sub.getRetryCount() == plan.attempt()
                && plan.cycleAnchor().equals(sub.billingCycleAnchor());
    }

    /** 기록을 남긴 청구 시도. amount 는 결제사에 청구할 금액이고 결제 행의 금액과 같다. */
    public record OpenedAttempt(Long paymentId, long amount) {}

    /**
     * 선점된 merchant_uid 가 "결제되지 않은 채 끝난 시도"인지 확인
     *
     * - openAttempt 가 중복으로 막혔을 때, 세 경우를 구분해야 한다.
     *   1) PENDING/SUCCEEDED: 다른 배달이 지금 처리 중이거나 이미 청구됐다 → 중단해야 한다.
     *   2) FAILED: 직전 실행이 이 수단으로 시도했다 거절당한 뒤 끊긴 것이다(롤링 배포 중 재배달 등).
     *      → 다음 결제수단으로 이어가야 한다. 여기서 같이 중단하면 폴백이 영원히 1번 수단에서 막혀
     *      스윕이 몇 번을 돌아도 같은 지점에서 멈추고 구독이 고착된다.
     *   3) CANCELED: 결제사가 그 결제를 취소로 답한 것이다. 낸 돈이 없으므로 2)와 같이 이어간다. 여기서 중단하면
     *      구독이 같은 merchant_uid 에서 매번 멈춰 다시는 청구되지 않는다.
     *
     * - 별도 트랜잭션인 이유: 삽입이 제약 위반으로 실패하면 그 트랜잭션은 이미 abort 상태라
     *   같은 트랜잭션에서 이어서 조회하면 "current transaction is aborted" 가 난다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public boolean isClosedWithoutPayment(String merchantUid) {
        Payment existing = paymentQueryMapper.findByProviderSessionId(merchantUid);
        return existing != null
                && (existing.getStatus() == PaymentStatus.FAILED || existing.getStatus() == PaymentStatus.CANCELED);
    }

    /**
     * 확정 실패로 닫기
     * - 아임포트가 명시적으로 거절한 경우에만 호출한다. 승인 여부가 불명이면 PENDING 으로 남겨
     *   대사 배치가 판단하게 해야 한다.
     * - 여기서 못 닫고 죽어도 PENDING 인 채로 대사가 같은 결론(failed)을 내므로 수렴한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markAttemptFailed(Long paymentId, LocalDateTime failedAt) {
        paymentRepository.findById(paymentId).ifPresent(payment -> {
            if (payment.getStatus() == PaymentStatus.PENDING) {
                payment.markAsFailed(failedAt);
                paymentRepository.save(payment);
            }
        });
    }
}
