package com.ottproject.ottbackend.repository;

import com.ottproject.ottbackend.entity.PaidPlayback;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * 유료 회차 재생 시각 리포지토리
 *
 * 이 행의 락이 재생 주소 발급과 환불 요청을 직렬화한다. 두 쪽 모두 락 구간에 외부 호출이 없다.
 */
public interface PaidPlaybackRepository extends JpaRepository<PaidPlayback, Long> {

    /**
     * 유료 회차 재생 기록. 무료 회차(1~3화)면 아무것도 쓰지 않고 0 을 돌려준다.
     * 여러 기기·서버의 요청이 늦게 도착해도 시각이 뒤로 가지 않는다.
     */
    @Modifying
    @Query(
            value =
                    """
                    insert into paid_playbacks (user_id, last_played_at)
                    select :userId, cast(:playedAt as timestamp) from episodes where id = :episodeId and episode_number >= 4
                    on conflict (user_id) do update
                    set last_played_at = greatest(paid_playbacks.last_played_at, excluded.last_played_at)
                    """,
            nativeQuery = true)
    int recordPlayed(
            @Param("userId") Long userId,
            @Param("episodeId") Long episodeId,
            @Param("playedAt") LocalDateTime playedAt);

    /** 재생한 적 없는 사용자도 findByUserIdForUpdate 로 잠글 수 있게 빈 행을 만든다. */
    @Modifying
    @Query(
            value = "insert into paid_playbacks (user_id) values (:userId) on conflict (user_id) do nothing",
            nativeQuery = true)
    int createIfAbsent(@Param("userId") Long userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from PaidPlayback p where p.userId = :userId")
    Optional<PaidPlayback> findByUserIdForUpdate(@Param("userId") Long userId);
}
