-- 사용자마다 마지막으로 유료 회차(4화 이상)의 재생 주소를 받은 시각
-- 환불 판정이 결제 시각과 비교한다. 진행률(episode_progress)은 사용자가 지우거나 되감을 수 있어 그것만으로는 판정할 수 없다.
-- users 의 열로 두지 않는다: 결제 확정이 users 행을 잠그므로 재생이 결제 처리를 기다리게 된다.
CREATE TABLE paid_playbacks (
    user_id BIGINT PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE, -- 계정이 지워지면 함께 삭제
    last_played_at TIMESTAMP -- 재생한 적 없이 환불을 요청하면 잠글 행만 만들고 비워 둔다
);
