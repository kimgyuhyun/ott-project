package com.ottproject.ottbackend.entity;

import jakarta.persistence.*;
import java.time.LocalDateTime;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * 사용자가 마지막으로 유료 회차(4화 이상)의 재생 주소를 받은 시각
 *
 * - 환불 판정의 근거다. 진행률과 달리 사용자가 지우거나 되돌릴 수 없다.
 * - 결제 시각 이후에 재생했는지만 보면 되므로 회차별로 남기지 않고 사용자당 한 행만 둔다.
 * - 쓰기는 PaidPlaybackRepository 의 upsert 로만 한다. 시각이 뒤로 가지 않는 것을 그 문장이 보장한다.
 */
@Entity
@Table(name = "paid_playbacks")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaidPlayback {

    @Id
    @Column(name = "user_id")
    private Long userId;

    @Column(name = "last_played_at")
    private LocalDateTime lastPlayedAt; // 재생한 적이 없으면 비어 있다(환불 요청이 잠그려고 만든 행)

    /** 기준 시각(결제 시각) 이후에 재생했는가 */
    public boolean isPlayedSince(LocalDateTime since) {
        return lastPlayedAt != null && !lastPlayedAt.isBefore(since);
    }
}
