-- 운영자가 방영 상태나 완결 여부를 직접 고친 작품 표시. 켜진 작품은 재수집이 방영 정보를 덮어쓰지 않는다.
-- curated 를 함께 쓰지 않는다. 제목만 고친 작품의 방영 상태까지 멈추고, 상태만 고친 작품의 제목 보강까지 막힌다.
ALTER TABLE anime ADD COLUMN status_curated BOOLEAN NOT NULL DEFAULT FALSE;

-- 수집은 두 값을 항상 맞춰 저장한다. 어긋난 작품은 운영자가 완결 여부를 고친 것이다.
UPDATE anime SET status_curated = TRUE
WHERE mal_id IS NOT NULL AND is_completed <> (status = 'COMPLETED');
