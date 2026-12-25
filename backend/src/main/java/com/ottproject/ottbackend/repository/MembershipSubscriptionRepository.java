package com.ottproject.ottbackend.repository;

import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.enums.MembershipSubscriptionStatus;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

/**
 * MembershipSubscriptionRepository
 *
 * 큰 흐름
 * - 구독 엔티티의 CUD 및 상태/기간 기준 조회를 제공하는 JPA 리포지토리.
 *
 * 메서드 개요
 * - findActiveEffectiveByUser: 주어진 시점(now)에 이용할 수 있는 사용자 구독(ACTIVE) 조회. 갱신 유예 중인 구독을 포함한다
 * - findTopByUser_IdOrderByStartAtDesc: 사용자 최근 구독(상태 무관) 조회
 * - findActiveEffectiveByUserForUpdate: 유효한 구독을 고치는 경로용 행 락 조회
 * - findAllByUserAndStatusInForUpdate: 주어진 상태들의 구독 전체 조회(탈퇴 시 즉시 해지 대상)
 */
@Repository
public interface MembershipSubscriptionRepository extends JpaRepository<MembershipSubscription, Long> {
    // 이용 자격 판정용. 갱신 청구를 기다리는 구독(MembershipSubscription.RENEWAL_GRACE)도 유효하다.
    // 구독을 고치는 경로는 이 조회가 아니라 유예가 없는 findActiveEffectiveByUserForUpdate 를 쓴다: 이미 끝난 기간에는
    // 차액이나 플랜 변경을 적용할 것이 없다. 차액 환불만 기간이 끝나 자동 청구를 기다리는 구독도 고친다: 플랜이 다음 청구
    // 금액을 정한다.
    default Optional<MembershipSubscription> findActiveEffectiveByUser(
            Long userId, MembershipSubscriptionStatus status, LocalDateTime now) {
        return findActiveEffectiveOrRenewingByUser(
                userId, status, now, now.minus(MembershipSubscription.RENEWAL_GRACE));
    }

    // 가독성을 위한 JPQL 메서드로 대체
    // limit 1 은 필수다: 유효한 구독이 둘 이상이면 Optional 반환 타입 때문에
    // IncorrectResultSizeDataAccessException 이 터진다(정렬만으로는 한 건으로 좁혀지지 않는다).
    // 무기한 구독(endAt=null)이 있는 사용자가 재구독하면 subscribe() 가 연장 분기를 타지 못해
    // 겹치는 ACTIVE 구독이 실제로 생기며, 그 사용자의 구독 조회가 영구히 500 이 됐다.
    @Query(
            """
		select s from MembershipSubscription s
		where s.user.id = :userId
		  and s.status = :status
		  and s.startAt <= :now
		  and (s.endAt is null or s.endAt >= :now
		       or (s.autoRenew = true and s.cancelAtPeriodEnd = false and s.endAt >= :graceFrom))
		order by s.startAt desc
		limit 1
	""")
    Optional<MembershipSubscription> findActiveEffectiveOrRenewingByUser(
            @Param("userId") Long userId,
            @Param("status") MembershipSubscriptionStatus status,
            @Param("now") LocalDateTime now,
            @Param("graceFrom") LocalDateTime graceFrom);

    // 지금 유효한 구독을 고치려는 경로 전용 조회(위 조회에서 갱신 유예를 빼고 비관적 쓰기 락을 더한 것).
    //
    // 락이 필요한 이유: 이 엔티티의 UPDATE 는 전체 컬럼을 쓴다. 잠그지 않고 읽어 고치면 그사이 다른 경로가 커밋한
    // 변경을 읽어둔 옛 값으로 되돌린다(차액 결제 확정 중에 커밋된 해지 예약이 사라졌다).
    // - 대기형이다. 기다렸다가 앞선 변경 위에 내 변경을 얹는 것이 원하는 결말이다. 대기 상한은 호출자가 같은 트랜잭션에서
    //   UserRepository.limitLockWait 로 건다.
    // - 락 순서는 payments → users → subscriptions 다. 구독을 잠근 뒤에 앞의 두 테이블 행을 잠그지 않는다.
    // - 이미 영속성 컨텍스트에 올라온 엔티티는 이 조회가 값을 새로 채우지 않는다. 같은 트랜잭션에서 락 없는 조회로
    //   먼저 읽지 말고 이 조회로 처음 읽는다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
            """
		select s from MembershipSubscription s
		where s.user.id = :userId
		  and s.status = :status
		  and s.startAt <= :now
		  and (s.endAt is null or s.endAt >= :now)
		order by s.startAt desc
		limit 1
	""")
    Optional<MembershipSubscription> findActiveEffectiveByUserForUpdate(
            @Param("userId") Long userId,
            @Param("status") MembershipSubscriptionStatus status,
            @Param("now") LocalDateTime now);

    // 최근 구독(상태 무관). 재결제가 이 행을 연장하거나 되살리므로 잠그고 읽는다(이유와 대기 상한은 위와 같다).
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<MembershipSubscription> findTopByUser_IdOrderByStartAtDesc(Long userId);

    // 해지·탈퇴·환불이 정리할 구독 조회(ACTIVE + PAST_DUE).
    // endAt 조건을 넣지 않는다: 만료됐는데도 PAST_DUE 로 남아 던닝 재시도가 도는 구독을 놓치면,
    // 익명화된 계정에 계속 결제가 시도된다.
    // findActiveEffectiveByUser 와 달리 limit 1 을 쓰지 않는다. 그쪽은 "지금 유효한 구독 하나"를 고르는
    // 조회라 최신 한 건이면 되지만, 여기는 남기면 안 되는 것을 전부 걷어내는 것이 목적이다.
    // 위에 적힌 이유로 겹치는 ACTIVE 구독이 실제로 생기고 ACTIVE 와 PAST_DUE 가 공존할 수도 있는데,
    // 한 건만 끊으면 남은 구독이 autoRenew=true 인 채로 살아남아 정기결제 배치(ACTIVE/PAST_DUE +
    // autoRenew ON 이 대상)가 익명화된 계정에 계속 청구한다.
    //
    // 해지는 청구 확정이 끝나면 확정된 상태로 진행한다. 호출자의 트랜잭션에서 대기 상한을 건다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query(
            """
            select s from MembershipSubscription s
            where s.user.id = :userId and s.status in :statuses
            order by s.id
            """)
    List<MembershipSubscription> findAllByUserAndStatusInForUpdate(
            @Param("userId") Long userId, @Param("statuses") Collection<MembershipSubscriptionStatus> statuses);

    // 재청구 경로 동시 실행 직렬화용 비관적 쓰기 락 조회.
    // retryCount 가드는 커밋 후에만 유효해서, MQ 중복 배달 시 첫 처리 커밋 전에 두 번째가
    // 들어오면 둘 다 가드를 통과해 결제 API 가 두 번 호출된다.
    //
    // NOWAIT 인 이유(lock.timeout = 0)
    // - 경합에서 진 쪽은 기다려도 소득이 없다. 앞선 트랜잭션이 커밋되고 나면 retryCount 가 올라가 있어
    //   prepareRetry 의 스테일 가드에 걸려 그대로 폐기된다. 폐기될 메시지 때문에 컨슈머 스레드를
    //   붙잡아 둘 이유가 없으므로 즉시 실패시킨다. 폐기된 건은 스윕 배치(nextBillingAt)가 다음 주기에 복구한다.
    // - 대기가 정답인 반대 사례는 PaymentRepository.findByIdForUpdate 주석 참고. 기다려서 보게 될 상태가
    //   내 작업을 정상 종료시키느냐(대기), 어차피 폐기시키느냐(NOWAIT)로 갈린다.
    // - 이 락 구간 안에 외부 호출은 없다. 예전에는 구독 행을 잠근 채 PG 를 호출해 락 보유 시간이 PG 응답
    //   시간에 묶였지만, 지금은 retryBilling 이 PG 호출을 2단계로 떼어내 트랜잭션·락 밖에서 끝낸다.
    //   여기에 외부 호출을 다시 들여놓지 말 것(ARCHITECTURE 9절).
    // - PostgreSQL 은 문장 수준에서 NOWAIT/SKIP LOCKED 만 지원한다. 임의의 대기 시간(예: 10초)을 주면
    //   Hibernate 방언이 그냥 FOR UPDATE 로 떨어뜨려 조용히 무시되므로, 여기서 쓸 수 있는 값은 0 뿐이다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "0"))
    @Query("select s from MembershipSubscription s where s.id = :id")
    Optional<MembershipSubscription> findByIdForUpdate(@Param("id") Long id);

    // 위와 같은 행 락이지만 기다린다. 예약된 플랜 변경을 적용하는 경로가 쓴다: 경합에서 졌다고 건너뛰면 같은 배치가 곧바로
    // 옛 플랜 가격으로 청구한다. 대기 상한은 호출자가 UserRepository.limitLockWait 로 건다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from MembershipSubscription s where s.id = :id")
    Optional<MembershipSubscription> findByIdForUpdateWaiting(@Param("id") Long id);

    // 예약된 플랜 변경을 적용하는 경로 전용 조회.
    //
    // fetch join 인 이유(ARCHITECTURE 3절 [상황] @Query): 변경 안내 메일은 트랜잭션 밖에서 보내야 하는데
    // (4절 — 트랜잭션 안에서 이메일을 발송하지 않는다), user 와 nextPlan 은 LAZY 라 초기화하지 않은 채
    // 밖으로 들고 나가면 발송 시점에 LazyInitializationException 이 난다. 여기서 함께 읽어 두면
    // 트랜잭션이 끝나 준영속이 돼도 이미 초기화된 값이라 그대로 읽힌다.
    //
    // nextPlan 이 inner join 인 것은 의도다. 매퍼가 대상을 고른 뒤 이 조회 사이에 다른 경로가 예약을
    // 이미 적용했다면 next_plan_id 가 비어 결과가 없고, 그 건은 건너뛰는 것이 맞다.
    //
    // 여기에 @Lock 을 붙이지 않는다. FOR UPDATE 는 조인한 users·plans 행까지 잠가 락 순서(users → subscriptions)를 깬다.
    // 호출자가 findByIdForUpdateWaiting 으로 구독 행만 먼저 잠근 뒤 부른다.
    @Query(
            """
		select s from MembershipSubscription s
		join fetch s.user
		join fetch s.nextPlan
		where s.id = :id
	""")
    Optional<MembershipSubscription> findWithUserAndNextPlanById(@Param("id") Long id);
}
