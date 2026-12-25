-- 결제 기준일(1~31). 종료일이 짧은 달의 말일로 당겨져도 다음 달에 되돌아올 날짜다.
-- NULL 을 허용한다. 이 컬럼을 모르는 이전 버전이 배포 중에 만든 구독은 비어 있고, 애플리케이션이 종료일의 날짜로 본다.
ALTER TABLE subscriptions ADD COLUMN billing_day INTEGER;

-- 이미 정해진 종료일과 다음 청구일은 바꾸지 않는다. 기준일은 다음 연장부터 쓰인다.
UPDATE subscriptions
SET billing_day = EXTRACT(DAY FROM end_at)
WHERE end_at IS NOT NULL;

-- 말일로 당겨진 구독은 시작한 날짜로 되돌린다. start_at 은 갱신해도 바뀌지 않지만, 연체 뒤 재결제처럼 중간에 기간을 새로 센
-- 구독도 그대로라 그것만으로는 근거가 되지 않는다. 시작일부터 한 주기씩 이어진 종료일마다 첫 시도에 성공한 재청구가 있고
-- 그 끝이 지금 종료일과 같은 구독만 되돌린다. 하나라도 어긋나면 위에서 넣은 종료일의 날짜를 둔다.
WITH RECURSIVE chain AS (
    SELECT s.id,
           s.start_at::date AS started_on,
           s.end_at::date AS ends_on,
           p.period_months,
           (s.start_at::date + make_interval(months => p.period_months))::date AS period_end
    FROM subscriptions s
    JOIN plans p ON p.id = s.plan_id
    WHERE p.period_months > 0
      AND EXTRACT(DAY FROM s.end_at) >= 28
      AND EXTRACT(DAY FROM s.start_at) > EXTRACT(DAY FROM s.end_at)
    UNION ALL
    SELECT c.id,
           c.started_on,
           c.ends_on,
           c.period_months,
           (c.period_end + make_interval(months => c.period_months))::date
    FROM chain c
    WHERE c.period_end < c.ends_on
      AND EXISTS (
          SELECT 1
          FROM payments pay
          WHERE pay.status = 'SUCCEEDED'
            -- 재청구 주문번호: rebill_{구독}_{청구한 주기의 종료일}_{시도 횟수}_{결제수단}
            AND starts_with(pay.provider_session_id,
                            'rebill_' || c.id || '_' || to_char(c.period_end, 'YYYYMMDD') || '_0_')
      )
)
UPDATE subscriptions s
SET billing_day = EXTRACT(DAY FROM c.started_on)
FROM chain c
WHERE c.id = s.id
  AND c.period_end = c.ends_on;
