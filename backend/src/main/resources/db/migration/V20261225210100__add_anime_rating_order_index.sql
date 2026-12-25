-- 평점순 정렬용 인덱스. 식은 AnimeQueryMapper.xml 의 rating_order 와 같아야 쓰인다.
-- 중단되면 무효 인덱스가 남는다. IF NOT EXISTS 는 무효 인덱스도 있다고 보므로 먼저 DROP 한 뒤 다시 적용한다.
CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_anime_active_rating_order
  ON anime (is_active, (COALESCE(NULLIF(rating, 0), external_score / 2, 0)) DESC, id DESC);
