# 아키텍처 결정 기록 (ADR)

결정 하나당 파일 하나. **왜 그렇게 했는지**와 **무엇을 포기했는지**를 남긴다.
"어떻게 동작하는가"는 `docs/` 의 다른 문서에 있고, 여기는 그 구조를 고른 이유만 적는다.

새 결정은 번호를 이어서 추가한다. 기존 결정을 뒤집을 때는 파일을 고치지 말고
새 ADR 을 쓰고 이전 것의 상태를 `대체됨(→ NNNN)` 으로 바꾼다.

| # | 결정 | 상태 | 근거의 성격 |
|---|---|---|---|
| [0001](0001-frontend-egress-block.md) | 프론트엔드 컨테이너의 아웃바운드를 차단한다 | 채택 | 실제 침해 2회 |
| [0002](0002-rolling-deploy-sequential.md) | 무중단 배포는 인스턴스 증설이 아니라 순차 교체로 한다 | 채택 | 실측 (502 164/197 → 0/374) |
| [0003](0003-sync-provisioning-async-side-effects.md) | 결제 확정과 구독 생성은 동기로, 부수효과만 이벤트로 분리한다 | 채택 (되돌린 결정) | 실제 정합성 사고 |
| [0004](0004-two-brokers.md) | 브로커를 Kafka 와 RabbitMQ 두 개 쓴다 | 채택 | 요구사항 성질 차이 |
| [0005](0005-kafka-no-auth.md) | Kafka 에 SASL 인증을 붙이지 않는다 | 채택 (조건부) | 전제 하나에 의존 — 재검토 조건 명시 |
| [0006](0006-jpa-write-mybatis-read.md) | 쓰기는 JPA, 조회는 MyBatis 로 나눈다 | 채택 | 외부 권고 — 1년 뒤 실측으로 재평가 |
| [0007](0007-shedlock-scheduler.md) | 다중 인스턴스 스케줄러는 ShedLock 분산락으로 하나만 돌린다 | 채택 | 실측 (50건 → 100건 → 50건) |
| [0008](0008-hls-cascade-signing.md) | HLS 서명은 엣지에서 검증하고 하위 URI 에 캐스케이드로 붙인다 | 일부 대체됨(조각 단위 서명 → 0019) | 대안 3개 비교 |
| [0009](0009-no-volume-noexec.md) | 명명 볼륨에는 noexec 를 걸지 않는다 | 채택 | 규칙 범위 밖 — 비용/이득 비교 |
| [0010](0010-ci-hands-digest-to-cd.md) | 배포할 이미지는 CI 가 digest 로 지목하고 CD 는 그것만 받는다 | 채택 | 실측 (RepoDigests 0번이 로컬 이름) |
| [0011](0011-drain-before-replace.md) | 롤링 교체 전에 인스턴스를 nginx 에서 뺀다(drain). 0002 를 보완 | 채택 | 실측 (502 51/0/0 → 0/0/0, 재시도 0) |
| [0012](0012-published-containers-keep-egress.md) | 호스트 포트를 공개하는 컨테이너의 아웃바운드는 망 설정으로 막지 않는다 | 채택 (조건부) | 실측 (NAT 끈 브리지도 아웃바운드 열림) |
| [0013](0013-migrate-outside-app.md) | DB 마이그레이션은 앱이 아니라 일회성 migrate 컨테이너가 한다 | 채택 | 실측 (앱·redis·frontend 에 슈퍼유저 비밀번호) |
| [0014](0014-web-tier-split.md) | 백엔드를 frontend 와 다른 망(web-api)에 두고 nginx 만 양쪽에 붙인다 | 채택 | 실측 (frontend → actuator 6/6 응답) |
| [0015](0015-hls-url-renewal.md) | HLS 서명 URL을 한 시간 단위로 발급하고 만료 시 재생을 복구한다. 0008을 보완 | 일부 대체됨(GET 발급 → 0021) | 만료 재현과 대안 비교 |
| [0016](0016-redis-aof-recovery.md) | 단일 Redis에 AOF를 적용하고 장애 응답과 복구 시간을 제한한다 | 채택 | 장애 전후 1,260건 및 데이터 복구 실측 |
| [0017](0017-concurrent-stream-limit.md) | Redis ZSET과 Lua로 동시 시청 수를 제한한다 | 일부 대체됨(GET/HEAD 출처 검사 → 0021) | 동시 요청 20건에서 허용 20 → 4 (5회) |
| [0018](0018-hls-hmac-signature.md) | HLS 서명을 HMAC-SHA256으로 전환한다 | 채택 | 고정 벡터와 로컬 처리시간 비교 |
| [0019](0019-hls-directory-signature.md) | HLS 조각의 서명을 디렉터리 단위로 재사용한다 | 채택 | 서명 호출 수와 로컬 처리시간 비교 |
| [0020](0020-redis-health-restart.md) | 응답하지 않는 단일 Redis를 워치독으로 재시작한다. 0016을 보완 | 채택 | SIGSTOP·AOF 복구 실측 |
| [0021](0021-stream-url-post-only.md) | 재생 주소 발급을 POST 로만 받는다 | 채택 | 대안 3개 비교 |

## 아직 안 쓴 후보

- CSP 를 nginx 가 아니라 프론트엔드 한 곳에서만 내려주는 결정
