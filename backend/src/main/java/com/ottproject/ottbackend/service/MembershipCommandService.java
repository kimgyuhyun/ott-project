package com.ottproject.ottbackend.service;

import com.ottproject.ottbackend.dto.MembershipPlanChangeRequestDto;
import com.ottproject.ottbackend.dto.MembershipPlanChangeResponseDto;
import com.ottproject.ottbackend.dto.MembershipSubscribeRequestDto;
import com.ottproject.ottbackend.entity.IdempotencyKey; // NEW
import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
import com.ottproject.ottbackend.enums.PlanChangeType;
import com.ottproject.ottbackend.exception.DuplicateIdempotentRequestException;
import com.ottproject.ottbackend.repository.MembershipPlanRepository;
import com.ottproject.ottbackend.repository.MembershipSubscriptionRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import java.time.LocalDateTime;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * MembershipCommandService
 *
 * 큰 흐름
 * - 구독 쓰기 흐름(신청/연장/해지)을 처리한다.
 * - 멱등키로 중복 요청을 방지하고, 현재 구독 상태에 맞는 해지 정책을 적용한다.
 *
 * 메서드 개요
 * - subscribe: 최근 구독 잔여기간 고려하여 시작점을 산정 후 활성 구독 생성/연장
 * - cancel: ACTIVE 말일 해지 예약, PAST_DUE 즉시 해지(멱등 지원)
 * - cancelImmediatelyForWithdrawal: 탈퇴 시 즉시 해지(잔여기간 환불 없이 소멸)
 */
@Service
@RequiredArgsConstructor
@Transactional
@Slf4j
public class MembershipCommandService {
    private final MembershipPlanRepository planRepository; // 플랜 조회(JPA)
    private final MembershipSubscriptionRepository subscriptionRepository; // 구독 변경(JPA)
    private final com.ottproject.ottbackend.repository.IdempotencyKeyRepository idempotencyKeyRepository; // 멱등키 저장소
    private final UserRepository userRepository; // 구독 결정 직렬화용 사용자 행 락
    private final MembershipNotificationService notificationService; // 알림 메일 서비스

    /**
     * 구독 신청/연장
     * - 실제 서비스 로직 기준(임시 처리가 아니라 도메인 규칙 반영)
     *
     * 활성 구독이 있으면 새 행을 만들지 않고 그 행을 연장한다
     * - 예전에는 남은 기간 끝부터 시작하는 구독 행을 하나 더 만들었다. 정기결제 배치는 행 단위로 청구하므로
     *   두 행이 각자 청구됐다: 이미 낸 다음 달에 또 청구하고, 그 뒤로는 매달 두 건씩 나갔다. 해지도 지금 유효한
     *   행 하나에만 걸려 나머지 행이 계속 청구됐다(#193, RepayWhileActiveDoubleBillingTest).
     * - 체크아웃이 활성 구독을 409 로 막지만, 막기 전에 이미 결제창을 연 두 탭은 둘 다 결제를 마친다.
     *   돈은 받았으므로 여기서 거절하지 않고 기간을 이어 붙인다.
     * - 이용 중인 플랜과 다른 플랜의 결제면 아무것도 바꾸지 않고 false 를 돌려준다. 이어 붙이면 낸 금액과 다른 플랜의
     *   기간이 된다. 돈을 돌려주는 것은 결제 확정 쪽이 한다.
     *
     * 사용자 행을 잠근다
     * - 잠그지 않으면 동시 확정 둘이 같은 "최근 구독"을 읽고 같은 종료일에서 출발해, 두 번 결제했는데
     *   기간은 한 번만 늘었다(실측 20회 중 20회). 잠근 뒤 읽으면 뒤에 온 쪽이 앞선 확정의 결과를 보고 그 위에 연장한다.
     *
     * @return 구독에 반영했으면 true, 다른 플랜을 이용 중이라 반영하지 않았으면 false
     */
    public boolean subscribe(Long userId, MembershipSubscribeRequestDto req) {
        MembershipPlan plan = planRepository
                .findByCode(req.planCode) // 플랜 조회
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "플랜이 존재하지 않습니다.")); // 400

        userRepository.limitLockWait("5s"); // 락 대기 상한(이 트랜잭션 한정). 락 구간에 외부 호출이 없어 정상이면 즉시 풀린다
        User user = userRepository
                .findByIdForUpdate(userId) // 같은 사용자의 구독 결정을 직렬화
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "사용자를 찾을 수 없습니다.")); // 404

        LocalDateTime now = LocalDateTime.now(); // 기준 시각
        var latestOpt = subscriptionRepository.findTopByUser_IdOrderByStartAtDesc(userId); // 최근 구독
        if (latestOpt.isPresent()) { // 최근 구독 존재
            MembershipSubscription latest = latestOpt.get();
            LocalDateTime latestEnd = latest.getEndAt(); // 최근 종료일
            boolean inUse = latest.getStatus() == MembershipSubscriptionStatus.ACTIVE
                    && (latestEnd == null || latestEnd.isAfter(now)); // 종료일이 없으면 무기한 구독이다
            if (inUse && !latest.getMembershipPlan().getId().equals(plan.getId())) {
                return false;
            }
            // 잔여기간이 있고, 현재 구독이 ACTIVE 상태인 경우에만 연장
            if (latestEnd != null
                    && latestEnd.isAfter(now)
                    && latest.getStatus() == MembershipSubscriptionStatus.ACTIVE) {
                latest.renewUntil(latestEnd.plusMonths(plan.getPeriodMonths()), now); // 종료일·다음 청구일을 함께 민다
                return true;
            }
            // 연체 중 재결제면 연체 행을 살린다(#200). 새 행을 만들면 연체 행이 자동갱신·재시도 대상으로 남아
            // 방금 낸 기간을 새 결제수단으로 또 청구했다. 결제한 플랜으로 바꾸고 지금부터 기간을 준다.
            // renewUntil 이 ACTIVE 복구·재시도 횟수 초기화·다음 청구일 이동을 함께 하므로, 배치는 이 행을 다시 뽑지 않고
            // 이미 예약된 재시도 메시지는 prepareRetry 의 "PAST_DUE 가 아니면 건너뜀" 가드에 걸려 버려진다.
            // 만료됐지만 배치가 아직 청구하지 않은 구독(ACTIVE + 자동갱신)도 같다. 새 행을 만들면 만료된 행이 청구
            // 대상으로 남아 다음 배치가 방금 낸 기간을 또 청구한다. 해지 예약으로 끝난 구독은 청구 대상이 아니므로
            // 되살리지 않고, 아래에서 자동갱신이 켜진 새 구독을 만든다.
            boolean expiredButRenewing = latest.getStatus() == MembershipSubscriptionStatus.ACTIVE
                    && latestEnd != null
                    && latest.isAutoRenew()
                    && !latest.isCancelAtPeriodEnd();
            if (latest.getStatus() == MembershipSubscriptionStatus.PAST_DUE || expiredButRenewing) {
                latest.changePlanTo(plan);
                latest.renewUntil(now.plusMonths(plan.getPeriodMonths()), now);
                return true;
            }
        }

        LocalDateTime end = now.plusMonths(plan.getPeriodMonths()); // 기간 산정
        MembershipSubscription sub = MembershipSubscription.createSubscription( // 엔티티 생성
                user, // FK 바인딩
                plan, // 플랜 설정
                now, // 시작
                end // 종료
                );
        sub.scheduleNextBillingAt(end); // 다음 청구 앵커

        subscriptionRepository.save(sub); // 저장
        return true;
    }

    /**
     * 플랜 변경 예약 취소
     * - nextPlan/planChangeScheduledAt/changeType 를 초기화하여 전환 예약을 해제한다.
     */
    public void cancelScheduledPlanChange(Long userId) {
        userRepository.limitLockWait("5s");
        LocalDateTime now = LocalDateTime.now();
        MembershipSubscription currentSubscription = subscriptionRepository
                .findActiveEffectiveByUserForUpdate(userId, MembershipSubscriptionStatus.ACTIVE, now)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "유효한 구독이 없습니다."));

        if (currentSubscription.getNextPlan() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "예약된 플랜 변경이 없습니다.");
        }

        currentSubscription.clearScheduledPlanChange();
    }

    private static final int MAX_CANCEL_KEY_LENGTH = 150; // 접두어와 사용자 번호를 붙여도 key_value(191자)에 들어간다

    /**
     * 해지 멱등키의 저장 값. idempotency_keys 는 환불·웹훅과 함께 쓰는 표라, 클라이언트가 보낸 값을 그대로 저장하면
     * 다른 용도나 다른 사용자의 키와 겹칠 수 있다. 용도와 사용자 번호를 붙여 본인의 해지끼리만 겹치게 한다.
     */
    private static String cancelIdempotencyKey(Long userId, String clientKey) {
        if (clientKey.length() > MAX_CANCEL_KEY_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "멱등키는 150자 이하여야 합니다.");
        }
        return "membership.cancel:" + userId + ":" + clientKey;
    }

    /**
     * 구독 해지
     * - 유효한 ACTIVE는 말일 해지, PAST_DUE는 즉시 해지
     * - 기간이 끝났어도 자동갱신이 켜진 ACTIVE 는 배치가 청구할 구독이므로 해지를 받는다. 갱신 유예가 지났어도 같다.
     */
    public void cancel(Long userId, com.ottproject.ottbackend.dto.MembershipCancelMembershipRequestDto req) {
        String idempotencyKey = (req != null && req.idempotencyKey != null && !req.idempotencyKey.isBlank())
                ? cancelIdempotencyKey(userId, req.idempotencyKey.trim())
                : null; // 멱등 키(선택 입력)

        if (idempotencyKey != null) {
            // 빠른 경로: 한참 전에 처리된 키면 여기서 걸러 예외/롤백 없이 끝낸다.
            // 경합은 막지 못한다(확인과 저장 사이가 벌어진다) — 실제 판정은 아래 선삽입이 한다.
            if (idempotencyKeyRepository.findByKeyValue(idempotencyKey).isPresent()) {
                return; // 이미 처리됨: 멱등 보장
            }
            // 멱등키 선삽입: 처리를 시작하기 전에 먼저 넣어 유니크 제약이 동시 요청을 판정하게 한다.
            // saveAndFlush 로 INSERT 를 여기서 확정시켜, 제약 위반을 이 자리에서 잡아 전용 예외로 좁힌다.
            //
            // 순서가 핵심이다. 예전에는 조회로 분기한 뒤 맨 끝에서 키를 저장했다(select-then-insert).
            // 동시 요청 둘 다 조회를 통과해 각자 해지 처리를 하고 안내 메일을 보낸 다음,
            // 뒤늦게 한쪽이 커밋 시점의 제약 위반으로 500 을 받고 롤백됐다.
            // 메일은 트랜잭션을 따르지 않으므로 사용자에게는 해지 안내가 두 번 도착했다.
            try {
                idempotencyKeyRepository.saveAndFlush(IdempotencyKey.createIdempotencyKey(
                        idempotencyKey, "membership.cancel", null, LocalDateTime.now()));
            } catch (DataIntegrityViolationException e) { // 동시 요청 경합에서 진 쪽
                throw new DuplicateIdempotentRequestException("membership.cancel", idempotencyKey, e);
            }
        }

        userRepository.limitLockWait("5s");
        // 재청구가 연장한 행은 락을 얻은 뒤 판정해야 연장된 기간을 보존할 수 있다.
        List<MembershipSubscription> subscriptions = subscriptionRepository.findAllByUserAndStatusInForUpdate(
                userId, List.of(MembershipSubscriptionStatus.ACTIVE, MembershipSubscriptionStatus.PAST_DUE));
        LocalDateTime now = LocalDateTime.now();
        MembershipSubscription latestActive = null;
        User pastDueUser = null;
        for (MembershipSubscription subscription : subscriptions) {
            if (subscription.getStatus() == MembershipSubscriptionStatus.PAST_DUE) {
                subscription.applyImmediateCancellation(now);
                pastDueUser = subscription.getUser();
            } else if (subscription.getStatus() == MembershipSubscriptionStatus.ACTIVE
                    && !subscription.getStartAt().isAfter(now)
                    && (subscription.getEndAt() == null
                            || !subscription.getEndAt().isBefore(now)
                            || subscription.isAutoRenew())) {
                subscription.scheduleCancellationAtPeriodEnd();
                if (latestActive == null || subscription.getStartAt().isAfter(latestActive.getStartAt())) {
                    latestActive = subscription;
                }
            }
        }

        if (latestActive == null && pastDueUser == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "유효한 구독이 없습니다.");
        }
        if (latestActive != null) {
            notificationService.sendCancelAtPeriodEnd(latestActive.getUser(), latestActive);
        }
        if (pastDueUser != null) {
            notificationService.sendPastDueCancellation(pastDueUser);
        }
    }

    /**
     * 탈퇴 시 구독 즉시 해지
     * - 잔여기간은 환불 없이 소멸시킨다(탈퇴는 되돌릴 수 없으므로 말일 해지 예약으로 둘 수 없다).
     * - 구독이 없어도 탈퇴는 진행돼야 하므로 예외를 던지지 않는다.
     * - 멱등키를 받지 않는다: 탈퇴는 한 번뿐이고, 상태를 CANCELED 로 설정하는 것 자체가 멱등이다(6절).
     * - 안내 메일을 보내지 않는다: 이 시점 사용자 이메일은 곧 익명화된다.
     * - 한 건이 아니라 전부 끊는다: 겹치는 ACTIVE 구독이 실제로 생기므로, 하나만 끊으면 남은 구독이
     *   autoRenew=true 로 살아남아 정기결제 배치가 익명화된 계정에 계속 청구한다.
     */
    public void cancelImmediatelyForWithdrawal(Long userId) {
        // 호출자(탈퇴)가 이 뒤에 사용자 행을 고친다. 구독을 먼저 잠그면 users → subscriptions 순서로 잠그는
        // subscribe 와 서로를 기다리므로, 사용자 행을 먼저 잠근다.
        userRepository.limitLockWait("5s");
        userRepository.findByIdForUpdate(userId);
        List<MembershipSubscription> subs = subscriptionRepository.findAllByUserAndStatusInForUpdate(
                userId,
                List.of(
                        MembershipSubscriptionStatus.ACTIVE,
                        MembershipSubscriptionStatus.PAST_DUE)); // 구독 없는 사용자도 탈퇴하므로 빈 목록이면 그대로 끝난다
        // 던닝 중단 코드는 따로 두지 않는다: RecurringBillingService.prepareRetry 가
        // "PAST_DUE 아니거나 autoRenew=false 면 skip" 가드를 가지고 있어, 여기서 CANCELED + autoRenew=false 가
        // 되는 순간 재시도가 자동으로 멈춘다.
        LocalDateTime now = LocalDateTime.now();
        for (MembershipSubscription sub : subs) {
            sub.applyImmediateCancellation(now);
        }
    }

    /**
     * 멤버십 정기결제 다시 시작
     * - autoRenew를 true로 변경하고 cancelAtPeriodEnd를 false로 변경
     * - 해지 예약을 취소하고 정기결제를 재개한다
     */
    public void resume(Long userId) {
        userRepository.limitLockWait("5s");
        LocalDateTime now = LocalDateTime.now();
        MembershipSubscription sub = subscriptionRepository
                .findActiveEffectiveByUserForUpdate(userId, MembershipSubscriptionStatus.ACTIVE, now)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "유효한 구독이 없습니다."));

        // 해지 예약 상태인지 확인
        if (!sub.isCancelAtPeriodEnd()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "해지 예약된 멤버십이 아닙니다.");
        }

        sub.resumeAutoRenewal(); // 자동갱신 재시작 + 말일 해지 예약 해제

        // 알림: 정기결제 재시작 안내 메일 발송
        notificationService.sendResumeNotification(sub.getUser(), sub);
    }

    /**
     * 멤버십 플랜 변경
     * - 업그레이드: 즉시 적용 + 차액 결제
     * - 다운그레이드: 다음 결제일부터 적용
     */
    public MembershipPlanChangeResponseDto changePlan(Long userId, MembershipPlanChangeRequestDto request) {
        // 현재 활성 구독 조회
        userRepository.limitLockWait("5s");
        LocalDateTime now = LocalDateTime.now();
        MembershipSubscription currentSubscription = subscriptionRepository
                .findActiveEffectiveByUserForUpdate(userId, MembershipSubscriptionStatus.ACTIVE, now)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "유효한 구독이 없습니다."));

        // 새로운 플랜 조회
        MembershipPlan newPlan = planRepository
                .findByCode(request.getNewPlanCode())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "플랜이 존재하지 않습니다."));

        // 같은 플랜인지 확인
        if (currentSubscription.getMembershipPlan().getId().equals(newPlan.getId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "현재와 같은 플랜입니다.");
        }

        // 변경 유형 판단 (가격 기준)
        PlanChangeType changeType = newPlan.getPrice().getAmount()
                        > currentSubscription.getMembershipPlan().getPrice().getAmount()
                ? PlanChangeType.UPGRADE
                : PlanChangeType.DOWNGRADE;

        // 업그레이드는 차액을 실제로 청구하는 경로가 이 API 에 없다. 여기서 플랜을 바꿔주면
        // 결제 없이 상위 플랜을 받아내는 뒷문이 된다(프론트도 업그레이드는 차액 결제 API 를 쓴다).
        if (changeType == PlanChangeType.UPGRADE) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST, "업그레이드는 차액 결제 API(/api/proration-payments)를 사용해야 합니다.");
        }
        return handleDowngrade(currentSubscription, newPlan);
    }

    /**
     * 다운그레이드 처리
     * - 다음 결제일부터 적용
     */
    private MembershipPlanChangeResponseDto handleDowngrade(
            MembershipSubscription subscription, MembershipPlan newPlan) {
        // 다음 결제일부터 적용하도록 예약
        subscription.schedulePlanChange(newPlan, subscription.getNextBillingAt(), PlanChangeType.DOWNGRADE);

        return MembershipPlanChangeResponseDto.builder()
                .changeType(PlanChangeType.DOWNGRADE)
                .effectiveDate(subscription.getNextBillingAt())
                .prorationAmount(null)
                .message("다음 결제일(" + subscription.getNextBillingAt().toLocalDate() + ")부터 " + newPlan.getName()
                        + " 플랜이 적용됩니다.")
                .build();
    }
}
