#!/usr/bin/env bash
# 이미지를 레지스트리에 올린다. 실패하면 10초, 30초를 쉬고 다시 올려 최대 3번 시도한다.
# 레지스트리가 레이어를 다 받고도 마지막 매니페스트 등록에서 "blob unknown to registry" 로
# 거절할 때가 있다. 한 번에 포기하면 CI 가 실패해 배포까지 건너뛴다. 작업을 다시 돌리면 이미지를 새로 빌드하지만,
# 여기서는 같은 이미지를 다시 올린다. 세 번 다 실패하면 작업을 다시 돌린다.
#
# 재시도로 통과해도 실패는 매번 경고로 남긴다. 남기지 않으면 레지스트리가 자주 실패해도 드러나지 않는다.
set -euo pipefail

: "${IMAGE_REPO:?IMAGE_REPO required}"
: "${IMAGE_TAG:?IMAGE_TAG required}"

for attempt in 1 2 3; do
  if docker push "${IMAGE_REPO}:${IMAGE_TAG}"; then
    exit 0
  fi
  echo "::warning title=Image push failed::attempt ${attempt}/3 failed for ${IMAGE_REPO}:${IMAGE_TAG}"
  case $attempt in
    1) sleep 10 ;;
    2) sleep 30 ;;
  esac
done

echo "::error title=Image push failed::all 3 attempts failed for ${IMAGE_REPO}:${IMAGE_TAG}"
exit 1
