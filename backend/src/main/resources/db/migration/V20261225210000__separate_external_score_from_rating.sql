-- rating·rating_count 는 회원 별점(5점 만점)만 담고, 수집처의 점수(10점 만점)는 external_score 에 둔다.
-- 회원 별점이 없는 작품의 rating 은 NULL 이다. external_score 는 평점순 정렬에만 쓴다.
ALTER TABLE anime ADD COLUMN external_score DOUBLE PRECISION;

-- 별점이 없는 작품: 지금 rating 은 회원이 준 값이 아니므로 옮긴다. 0 은 점수가 없다는 뜻이다.
-- 수집한 작품은 10점 만점이고, mal_id 가 없는 데모 작품은 5점 만점이라 두 배로 맞춘다.
-- mal_id 칸이 생기기 전에 수집한 작품도 mal_id 가 없으므로 5점이 넘으면 10점 만점으로 본다.
UPDATE anime a
SET external_score = CASE
        WHEN a.rating <= 0 THEN NULL
        WHEN a.mal_id IS NULL AND a.rating <= 5 THEN a.rating * 2
        ELSE a.rating
    END,
    rating = NULL,
    rating_count = 0
WHERE NOT EXISTS (SELECT 1 FROM ratings r WHERE r.ani_id = a.id);

-- 별점이 있는 작품: 수집한 점수는 별점에 덮여 남아 있지 않다. 다시 수집하면 채워진다.
UPDATE anime a
SET rating = agg.avg_score,
    rating_count = agg.cnt
FROM (
    SELECT ani_id, AVG(score) AS avg_score, COUNT(*)::int AS cnt
    FROM ratings
    GROUP BY ani_id
) agg
WHERE a.id = agg.ani_id;

-- 10점 만점 점수가 다시 섞이는 것을 막는다.
ALTER TABLE anime ADD CONSTRAINT ck_anime_rating_max_5 CHECK (rating <= 5);

-- 평점순 정렬이 rating 한 칸이 아니게 되어 더 쓰이지 않는다. 다음 마이그레이션이 새 정렬식으로 만든다.
DROP INDEX IF EXISTS idx_anime_active_rating_desc_id_desc;
