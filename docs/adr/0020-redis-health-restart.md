# 0020. 응답하지 않는 단일 Redis를 워치독으로 재시작한다

- 상태: 채택
- 관련: [0016 Redis AOF 복구](0016-redis-aof-recovery.md) 보완, [운영 가이드](../operations.md)

## 배경

Redis 프로세스가 종료되면 Docker의 restart: unless-stopped 정책과 AOF로 복구된다. 프로세스가 멈춘 채 살아 있으면 종료를 기준으로 하는 재시작 정책과 기존 컨테이너 다운 감시가 감지하지 못하므로, 앱의 Redis 의존 요청은 사람이 조치할 때까지 503을 반환할 수 있다.

## 결정

- 기본 compose의 Redis 서비스에 비밀번호 없이 PING을 보내고 응답 줄이 PONG 또는 NOAUTH Authentication required.인 경우에만 성공하는 healthcheck를 둔다. 인증 여부와 무관하게 생존 여부를 판단하므로 기본 compose에서 dev와 prod가 공유할 수 있다. 컨테이너 환경변수나 검사 명령에 비밀번호를 추가하지 않는다. 10초 간격, 3초 타임아웃, 3회 실패, 30초 기동 유예를 적용한다.
- 호스트 워치독이 5분마다 running 상태의 Redis Health.Status를 읽고 unhealthy이면 한 번 재시작하며 Discord로 알린다. 마지막 자동 재시작 시각을 상태 파일에 먼저 기록한다. 그 뒤 30분 내 재발하거나 정상 응답이 확인되지 않은 채 장애가 지속되면 재시작을 막고 사람 확인을 요청한다. 첫 재알림은 1시간 후, 이후 6시간마다 한다. 정상 응답이 확인되면 이전 경보가 있을 때 한 번 복구를 알린다.
- starting, health 정보 없음, 미실행 상태에서는 Redis 생존 감시가 조치하지 않는다. 종료 감시는 기존 컨테이너 다운 감시가 맡는다.

## 대안

| 대안 | 판단 |
|---|---|
| 복제본과 Sentinel | 같은 PC 안에서는 호스트 장애를 함께 겪고, 프로세스 멈춤을 해결하기 위해 프로세스와 복제 운영 부담이 늘어난다. |
| autoheal 컨테이너 | 재시작 권한을 위해 Docker 소켓 접근이 필요한 컨테이너를 추가해야 한다. |
| 호스트 워치독 | 기존 Docker 상태 검사, 예약 작업, Discord 발송 경로를 활용하고 재시작 제한도 구현할 수 있다. |

## 실측 (2026-12-21)

별도 Compose 프로젝트 redis-health-repro-20261221에서 운영과 동일한 고정 Redis 이미지 다이제스트, command(시험 비밀번호), 비루트 사용자, read_only, capability 제거, 메모리·CPU 제한, AOF everysec를 사용했다. 내부 전용망 및 별도 볼륨으로 격리하고 운영 데이터를 사용하지 않았다.

| 항목 | 결과 |
|---|---|
| 비밀번호 있는 Redis의 무인증 검사 | NOAUTH, healthy |
| 비밀번호 없는 Redis 검사 | PONG, healthy |
| CLIENT PAUSE 45000 ALL | 44초 관측 동안 healthy 유지 |
| SIGSTOP 후 unhealthy | 29.87초, 3초 타임아웃 3회 |
| 관측된 unhealthy를 워치독 순수 함수에 전달 | Restart=true, 자동 재시작 경보 결정 |
| docker restart 시작부터 인증된 PONG | 10.47초 |
| 재시작 전 기록한 시험 키 (2초 이상 경과) | 재시작 후 값 유지 |
| healthcheck 추가 후 up -d --no-deps redis | 컨테이너 ID 변경, 기존 볼륨의 시험 키 유지 |
| 합성 부하 후 AOF 로딩 | used_memory 248,634,456B, AOF 134,052,498B, 31,550키, 로딩 0.480초 |
| 합성 부하 후 재시작부터 PONG | 1.23초, 31,550키 유지 |

합성 데이터로 maxmemory 256MiB에 가까운 약 237MiB 사용을 재현했을 때 로딩이 0.480초였으므로 start_period 30초를 유지한다. 실제 운영 AOF 크기·디스크 상태에 따라 로딩은 달라질 수 있다. 시험 종료 후 임시 컨테이너, 네트워크, 볼륨을 제거하고 시작 전과 전체 컨테이너 이름 목록이 일치함을 확인했다.

## 한계와 배포 영향

- 정상 예약 실행을 전제로 healthcheck 실패 확인 약 39초와 워치독 주기 5분을 합쳐 약 6분 안에 재시작을 시도한다. Docker 엔진 또는 호스트 자체 장애는 감시 경로도 멈추게 한다.
- NOAUTH는 인증 없는 요청에 대한 생존 응답이다. CLIENT PAUSE ALL 중에도 응답해 명령 처리 정체를 잡지 못할 수 있다.
- 자동 재시작 뒤 30분 내 다시 응답하지 않거나 복구를 확인하지 못하면 사람이 확인해야 한다.
- 다음 CD에서 Redis healthcheck 설정 변경을 적용하는 up -d --no-deps ... redis는 Redis 컨테이너를 재생성한다. 몇 초 동안 Redis 의존 요청이 503을 반환할 수 있고 AOF everysec의 마지막 약 1초 쓰기는 유실될 수 있다. 기존 이름 있는 볼륨은 유지한다. 호스트 워치독 반영 절차는 [운영 가이드](../operations.md)에 기록한다.
