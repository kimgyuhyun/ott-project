-- 회차를 처음으로 90% 이상 본 시각. 다시 틀어 위치가 앞으로 돌아가도 정주행 목록에서 빠지지 않게 한다.
-- 이미 90% 이상인 행은 채우지 않는다. 정주행 조회가 지금 위치도 함께 보고, 위치가 바뀔 때 upsert 가 그 전 값으로 채운다.
-- 이 컬럼을 모르는 이전 버전이 배포 중에 저장한 행도 같은 규칙으로 센다.
ALTER TABLE episode_progress ADD COLUMN completed_at TIMESTAMP;
