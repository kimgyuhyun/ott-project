# 운영 가이드

## 보안 설정

설계 의도와 전체 목록은 `docs/security.md` 에 있다. 여기에는 운영 중 확인할 항목만 둔다.

### 네트워크 보안
- **포트 포워딩**: 운영은 80/443만 포워딩
- **SSH 접근**: 22번 포트는 닫고 GitHub Actions self-hosted runner로만 배포
- **내부 서비스**: 백엔드(8090), 프론트(3000), DB(5432), Redis(6379), Kafka, RabbitMQ는 컨테이너 내부 통신만 사용

### 개발 환경 보안
- **DB/Redis 외부 노출 방지**: `docker-compose.yml`에서 `127.0.0.1:5432:5432`, `127.0.0.1:6379:6379`로 루프백 바인딩
- **모바일 테스트**: LAN에서만 필요 시 `3000/8090` 접근 허용 (방화벽 프라이빗만)
- **DB/Redis 보안**: 반드시 루프백 유지

### 보안 헤더
- **적용 파일**: `nginx/nginx.prod.conf` — 헤더 목록과 의도는 `docs/security.md` 참고

## 환경 변수 관리

### 설정 파일
- **예시 파일**: `env.example`
- **주요 항목**:
  - DB (PostgreSQL)
  - Redis
  - OAuth2 (구글/카카오/네이버)
  - TMDB
  - BASE_URL/COOKIE_DOMAIN
  - Iamport

### 비밀키 관리
- **방식**: SOPS+age로 암호화한 `.env.enc`를 git에 커밋(값의 단일 소스). CD가 GitHub Secret `AGE_KEY`(age 개인키)로 복호화해 배포 시 `.env` 생성
- **보안**: 진짜 값은 `.env.enc` 한 곳에만 존재하고 GitHub엔 개인키만 보관 → 평문 원본이 어긋날 여지 없음

## 모니터링

`docker-compose.monitoring.yml` 로 Prometheus + Grafana + Loki 를 함께 띄운다.
배포 시 이 파일을 빼면 `--remove-orphans` 가 스택을 걷어가므로 `deploy.ps1` 이 항상 함께 묶는다.

- **지표(Prometheus)**: 백엔드 actuator 메트릭 수집. 응답 시간·에러율·JVM·커넥션 풀
- **로그(Loki)**: 애플리케이션이 push 방식으로 전송. 컨테이너 로그를 긁는 방식이 아니다
- **대시보드(Grafana)**: `127.0.0.1:3001` 루프백 바인딩. 외부 노출 없음(접근은 호스트에서만)
- **볼륨**: `prometheus_data`, `grafana_data`, `loki_data` 로 재시작 후에도 유지

### API 응답시간 p95

OTT Backend Overview 하단에서 `ott-backend` 의 `/api/.*` 요청만 본다. Actuator와 URI가 UNKNOWN인 요청은 제외한다. 평균 패널과 집계 범위가 다르다.

- 전체·인스턴스별 추이는 Grafana의 `$__rate_interval` 동안 버킷별 증가율을 각각 le, (instance, le)로 합산한 뒤 histogram_quantile로 95번째 백분위수를 추정한다. 원 단위는 초이며 Grafana가 자동 환산한다.
- 상위 10개 표는 조회 종료 직전 15분을 한 번 계산한다. 짧은 구간의 표본 부족을 줄이기 위해 추이보다 긴 고정 창을 쓴다. URI 템플릿별로 메서드를 합치며 요청이 적으면 한 건에도 순위가 달라진다. 같은 구간의 요청 수를 함께 확인한다.
- 배포 후 두 타깃의 `http_server_requests_seconds_bucket` 수집과 데이터소스 `ottprometheus` 연결을 확인한다. 요청이 있는 구간에서 전체 한 선과 인스턴스별 두 선, 중복 없는 URI 최대 10개를 확인한다. 무요청 시 NaN은 비교식에서 제외하므로 빈 구간을 0ms로 해석하지 않는다.

### 경보

- **규칙 파일**: `monitoring/rules/*.yml` → 컨테이너의 `/etc/prometheus/rules` 에 디렉터리로 마운트, `monitoring/prometheus.yml` 의 `rule_files` 가 읽는다
- **반영**: 배포 스크립트가 `promtool check config` 후 `docker exec ott-prometheus kill -HUP 1`(정지 아님, 재읽기 신호). `docker kill -s HUP` 는 쓰지 않는다 — Docker 가 신호 종류와 상관없이 "직접 멈춤" 으로 기록해, `restart: unless-stopped` 인데도 Docker 재시작 뒤 혼자 꺼진 채 남는다(2026-11-12 8일, 2026-12-17 41시간). 규칙 파일은 bind mount 라 내용만 바뀌면 컨테이너가 재생성되지 않는다 — 리로드가 없으면 배포는 성공했는데 옛 규칙이 계속 돈다
- **적재 확인**: `curl -s http://127.0.0.1:9090/api/v1/rules` — `promtool` 통과는 규칙이 실제로 로드됐다는 뜻이 아니다(빈 디렉터리도 유효한 설정이다)
- **화면**: Prometheus `127.0.0.1:9090/alerts`, Grafana 의 Alerting > Alert rules(데이터소스 관리 규칙)

**지금 거는 것 — 기준선이 필요 없는 절대값만**

| 경보 | 조건 | 근거 |
|---|---|---|
| `BackendInstanceDown` | 한 대만 수집 실패 또는 누락 1분 | warning, 실패한 instance 표시 |
| `BackendAllDown` | 두 대 모두 성공 없음 30초 | critical 한 건, 부분 장애 경보 해제 |
| `KafkaDlqInflow` | DLT 토픽 발행 24시간 합 > 0 | 정상값이 정의상 0. DLT 에는 소비자가 없어 자동 복구되지 않는다 |
| `DiskSpaceLow` / `DiskSpaceCritical` | 사용률 85%(15분) / 95%(5분) | 기준이 트래픽이 아니라 100% 라는 물리적 상한이다 |
| `BillingBatchStalled` | 마지막 완주로부터 8시간 경과 | 정상 주기가 관측이 아니라 cron(6h)으로 정의돼 있다. 한 번 거른 것은 봐주고 두 번째부터 잡는 값 |
| `BillingItemsFailing` | 마지막 배치의 청구 실패 구독 수 > 0 (15분) | 정상값이 정의상 0. 카드 거절은 던닝이 처리하는 정상 결과라 여기 잡히지 않는다 |
| `PaymentReconcileInconclusive` | 결제 대사 판정 불가 건수 30분 증가분 > 0 (`batch` 별) | 정상값이 정의상 0. 환불 선점은 정리 못 한 건(구독에 반영하지 못한 차액의 자동 환불이 계속 실패하는 건도 여기 잡힌다. 사용자가 다시 요청할 수 없는 환불이라 결제사 상태를 확인한다), PENDING 은 결제사 조회 실패(404 제외)·상태 판독 불가·금액 불일치·예외를 센다. 결제창 이탈과 ready 는 정상 미결이라 세지 않는다. 24시간을 넘긴 PENDING 은 결제사에 기록이 없거나(404) ready 면 CANCELED 로 닫고, 결론을 못 내면 매 주기 다시 센다. 재청구(`rebill_`)는 ready 여도 닫지 않고 센다. 승인 여부를 결제사 콘솔에서 확인한다. 24시간을 넘긴 차액 결제는 결제사에 기록이 있어도 자동으로 반영하지 않으므로, 결제사 상태를 확인해 환불할지 정한다 |

정기결제 배치는 사람이 트리거하지 않는 유일한 매출 경로라, 조용히 멈춰도 화면에 아무 변화가 없다(청구가 안 되면 오히려 조용하다). 그래서 지표 `billing_batch_last_success_timestamp_seconds` 를 두고 완주했을 때만 갱신한다 — 예외로 죽든 스케줄러가 발화하지 않든 값이 늙는 것은 같으므로 한 신호로 잡힌다. ShedLock 때문에 매 주기 두 인스턴스 중 하나만 실제로 돌므로 경보 식은 인스턴스별로 보지 않고 `max` 로 접는다.

배치는 구독 한 건이 예외로 터져도 나머지를 계속 청구한다(한 사람의 이상한 데이터가 전체 매출을 막지 않게 하려고). 그 격리가 완주 신호를 무디게 만들기 때문에 — 전원이 실패해도 완주는 완주다 — `billing_batch_failed_items` 를 짝으로 둔다. 위가 "돌았는가", 아래가 "제대로 됐는가" 다. 둘 중 하나만 있으면 감시에 구멍이 남는다.

두 식 모두 `max_over_time(...[30m])` 으로 감싼다. 이 지표들은 인스턴스마다 값이 다르고(ShedLock 때문에 배치를 실제로 돈 쪽만 갱신된다) `max` 로 접는데, 롤링 배포가 인스턴스를 순차 교체하는 동안 최신값을 들고 있던 시계열이 잠깐 사라지면 `max` 가 과거로 후퇴한다. 2026-08-11 04:09 에 `BillingBatchStalled` 가 이 경로로 한 평가 주기만 firing 해 디스코드까지 나갔다(그 시각 배치는 정상이었다). 창은 사라진 시계열의 마지막 값을 살려두는 용도이고, 값이 늙는 것 자체는 그대로 보이므로 진짜 정지는 늦게 잡히지 않는다.

DLQ 는 "크기"가 아니라 "유입"을 본다. 브로커측 큐 깊이를 주는 익스포터가 스택에 없어서, 백엔드 프로듀서 지표(`kafka_producer_topic_record_send_total`)의 topic 라벨로 DLT 발행 건수를 센다. 배포로 컨테이너가 교체되면 시계열이 끊겨 경보도 사라진다(적재는 DLT 에 그대로 남는다).

**백엔드 수집 장애 대응**

`up{job="ott-backend"}` 은 /actuator/prometheus 수집 성공(1)과 실패(0)를 나타낸다. 타깃이 빠지면 0조차 없어 두 고정 주소별로 누락도 검사한다. stale 표시가 없으면 마지막 샘플이 조회 범위에서 빠질 때까지 감지가 늦어진다. 주소나 대수가 바뀌면 두 규칙과 테스트도 함께 바꾼다.

- 2026-12-19 운영 up 14일 조회에서 수집 공백을 제외한 연속 0은 최대 두 샘플(약 30초)이었다. #287 순차 교체 때는 각 한 샘플씩 약 20초 간격으로 실패했다. 한 대 교체에는 관측 최대에 수집·평가 각 한 주기 여유를 더한다. 순차 교체 중 두 대 동시 실패는 정상 과정에 없으므로 두 평가 간격(30초)만 지속돼도 올린다. 한 대 복구 시 warning 대기 시간은 다시 시작한다.
- 수집과 평가가 각 15초라 실패 시작부터 firing까지 통상 부분 60~90초, 전체 30~60초다(타임아웃 별도). 릴레이 대기까지 약 6분 30초 / 6분이 걸릴 수 있다. 폴링 사이에 끝난 장애는 전달되지 않을 수 있다. 단계 전환 시 이전 경보 해소는 서비스 복구를 보장하지 않는다.
- 워치독은 컨테이너 침해 징후를 감시하고 로컬 업타임 모니터는 매분 https://localhost/ 접근을 확인한다. 수집 실패 시 /targets 오류와 배포 기록, 두 컨테이너 상태, 실제 API 응답을 따로 확인한다. 수집 성공만으로 API 정상 여부를 판단할 수 없고 Prometheus 자체 중단 시 규칙도 멈춘다.
- 계획된 단일 배포나 단일 구성으로 롤백할 때는 시작·종료 예정과 제외할 타깃을 공유한다. 해당 타깃의 지속 warning만 예상 경보로 취급하고 나머지 타깃을 확인한다. 교체가 1분 이상 걸려도 경보가 날 수 있다. HA 복귀 후와 배포 후에는 /api/v1/rules 에서 두 규칙의 health가 ok인지, 두 up이 1이고 /alerts 에 경보가 남지 않는지 확인한다.

**미룬 것과 거는 시점**

| 미룬 경보 | 왜 | 언제 |
|---|---|---|
| 오류율, 응답시간 p95 | 임계값이 정상 구간 기준선 위에서 정해져야 한다. 임의의 숫자는 오탐을 만들고, 반복되는 오탐은 경보를 무시하게 만든다 | 히스토그램 반영 후 정상 운영 데이터를 2주 이상 수집하고 기준선을 검토한 뒤 결정 |
| 인증 실패 급증 | "급증"의 기준선이 없다. 추가로 인증 실패는 전용 카운터가 없어 `http_server_requests_seconds_count` 의 상태코드로 유도해야 한다 | 위와 같은 시점에, 로그인 경로 실패율 기준선과 함께 |
| 배포 실패 | Prometheus 지표가 아니다. CD(GitHub Actions) 실패는 워크플로 알림 경로에서 잡아야 한다 | 채널은 정해졌다(디스코드 웹훅, 07fc30e). 남은 것은 워크플로에서 그 웹훅을 부르는 일 |

**알려진 한계(후속 과제)**

- **발송은 5분 주기 폴링이라 지연과 과잉 전달이 함께 있다**: Alertmanager 대신 `security/ott-alert-relay.ps1` 이 `/api/v1/alerts` 를 5분마다 읽어 디스코드로 넘긴다(07fc30e). 그래서 firing 부터 알림까지 최대 5분이 비고, 반대로 한 평가 주기만 뜬 경보도 그 순간에 걸리면 그대로 나간다 — 2026-08-11 04:09 의 `BillingBatchStalled` 오탐이 이 경로였다. 규칙에 `for` 를 붙여 릴레이가 줍기 전에 걸러내는 것이 현재 방어이고, 릴레이는 라벨별 신규·해소를 알리며 억제·그룹핑은 하지 않는다
- **호스트 디스크 감시**: 워치독이 5분마다 C: 여유 공간을 확인한다. 50GiB 미만이 60분 지속되면 주의, 20GiB 미만이면 즉시 위험 경보를 보낸다. 첫 재알림은 60분 뒤, 이후 6시간마다 보내며 55GiB 이상이면 복구를 한 번 알린다. 컨테이너 파일시스템 경보는 별도로 유지된다.

### 가용성 감시
- `security/ott-watchdog.ps1`: 5분마다 컨테이너 상태와 침해 징후를 본다. 컨테이너가 2회 연속 running 이 아니면 알리고, 계속 꺼져 있으면 1시간 뒤, 그 뒤 6시간마다 다시 알린다. 알림 판정은 `.\security\ott-watchdog.ps1 -SelfTest` 로 시험한다(실제 알림 없음)
  - Redis 생존 감시: 기본 compose의 healthcheck가 10초마다 무인증 PING을 보내 PONG 또는 NOAUTH 응답을 확인한다. 3초 타임아웃, 3회 실패, 기동 유예 30초를 적용한다. 5분 주기 워치독은 running 상태의 ott-redis가 unhealthy이면 약 6분 안에 재시작을 시도하고 Discord로 알린다. starting, health 정보 없음, 미실행 상태는 건너뛴다.
  - 재시작 제한: security/redis-health.state에 마지막 자동 재시작 시각을 먼저 기록한다. 30분 내 재발하거나 정상 응답이 확인되지 않은 장애가 계속되면 사람이 확인할 것을 알리고 재시작을 반복하지 않는다. 첫 재알림은 1시간 뒤, 이후 6시간마다 보내고 정상 응답 시 이전 경보가 있으면 한 번 복구를 알린다. CLIENT PAUSE ALL 중에는 NOAUTH가 응답해 감시가 놓칠 수 있다.
  - 배포: 다음 CD의 Redis 설정 변경 적용(up -d --no-deps ... redis)은 ott-redis를 재생성한다. 기존 AOF 볼륨은 유지되지만 몇 초 동안 Redis 의존 요청이 503을 반환하고 AOF everysec 특성상 마지막 약 1초 쓰기가 유실될 수 있다. 호스트 예약 작업은 C:\solo-project\ott-project\security\ott-watchdog.ps1을 직접 실행하므로 변경 병합 후 해당 작업 폴더를 main으로 갱신해야 새 워치독이 반영된다. [ADR 0020](adr/0020-redis-health-restart.md)에 격리 재현 수치와 결정 근거를 기록했다.
- `security/ott-uptime.ps1`: 1분마다 `https://laputa.kozow.com/` 를 호스트 안(`--resolve` 로 127.0.0.1)에서 본다. 가동률 기록(`uptime.log`), 다운·복구 알림. 다운이 이어지면 1시간 뒤, 그 뒤 6시간마다 다시 알린다
  - **자동 복구**: "443 연결 자체가 안 되는데(code=0) 컨테이너는 실행 중"이 10분 넘게 이어지면 호스트 포트 포워딩이 끊긴 것으로 보고 `docker restart ott-nginx` → 10분 뒤에도 같으면 `docker desktop restart` 순으로 조치하고 각각 Discord 로 알린다. 2026-12-01 의 46시간 다운(Docker 엔진 재기동 뒤 포워딩만 끊김, 재부팅으로 풀림)과 9/10·9/16·10/14·11/12 의 code=0 장기 다운이 이 모양이었다
  - **조치하지 않는 경우**: 배포 중(CD 러너의 `Runner.Worker` 프로세스, 손으로 돌린 `deploy*.ps1`), Docker 엔진 무응답, ott-nginx 미실행, nginx 가 뜬 지 10분 미만, HTTP 응답이 오는 다운(502 등은 nginx 가 살아 있다는 뜻). 한 다운에 Docker 재시작까지만 하고, nginx 재시작은 24시간 3회·Docker 재시작은 24시간 1회가 상한이다
  - **확인 안 된 것**: nginx 재시작만으로 포워딩이 되살아나는지. 복구 알림에 어떤 조치 뒤에 풀렸는지 적히므로 사례가 쌓이면 판단한다. 판정·분기 로직은 `.\security\ott-uptime.ps1 -SelfTest` 로 시나리오 시험을 돌린다(실제 조치·알림 없음)

## 백업과 복구

### DB 백업
- **스크립트**: `security/db-backup.ps1`
- **방식**: `pg_dump` + `pg_dumpall --globals-only` → age 로 암호화 → Cloudflare R2 업로드
- **파일 두 개**: `db_<시각>.sql.age`(데이터)와 `globals_<시각>.sql.age`(롤). 복원할 때 globals를 먼저 적용해야 `GRANT`가 통과한다 — 2026-08-30 이전 백업에는 globals가 없어 그대로는 복원되지 않는다
- **주기/보존**: 매일 04:00, 30일 보존. 예약 작업 `ott-db-backup`(로그 백업 `ott-log-backup` 과 함께 `security/register-backup-tasks.ps1` 이 등록, 관리자 권한)
- **실패 알림**: 어느 단계든 실패하면(`age`·`rclone` 은 종료 코드로 판정, `rclone` 은 연결 30초·무응답 5분 제한) 임시 파일을 지우고 Discord 로 알린다. 프로세스가 통째로 끝나 알림이 못 가는 경우는 04:15 점검이 "오늘 백업 없음"으로 잡는다. 예약 작업은 창이 닫혀 프로세스가 끝나지 않도록 `-NonInteractive -WindowStyle Hidden` 으로 돈다
- **복구**: 절차는 `restore-runbook.md`. 개인키는 repo·서버가 아닌 별도 비밀번호 관리자에 보관한다

### 복원 검증
- **스크립트**: `security/restore-drill.ps1` — 백업이 있다는 것과 복원이 된다는 것은 다르다. 그 차이를 정기적으로 확인한다
- **매일(개인키 불필요)**: `-Mode Check` — 오늘 날짜 덤프와 그 짝 globals 의 존재·age 형식·크기 급변. 04:15 예약 작업 `ott-restore-check`(`security/register-restore-check-task.ps1`)로 `db-backup.ps1` 뒤에 돌고, 실패하면 Discord 로 알린다. 04:00 전에 손으로 돌리면 실패가 정상이다
- **분기(개인키 필요)**: `-Mode Full -KeyFile <경로>` — 격리 스택(`-p ott-restore-test`)에 실제로 복원하고 스키마·데이터·`ott_app` 권한까지 확인 후 철거한다. 실서비스는 건드리지 않는다

### 로그 백업
- **스크립트**: `security/log-backup.ps1` — 로그를 호스트 밖으로 내보내 침해 시 삭제·조작에 대비

## Redis 장애 대응

### 확인과 복구

- 비로그인 작품 조회, 로그인 사용자 조회, 로그인 및 `/actuator/health` 상태를 분리해서 확인한다. 장애 중 세션과 로그인 제한에 의존하는 요청은 503 및 `Retry-After: 1`로 실패하고, 익명 트렌딩은 빈 목록을 반환한다. 로그인 제한을 해제하지 않는다.
- `docker ps --filter name=ott-redis`, `docker logs --tail 100 ott-redis`로 프로세스와 AOF 오류를 확인한다. Redis 인증 명령은 `docker exec -it ott-redis redis-cli --askpass`에서 비밀번호를 입력한 뒤 `PING`, `INFO persistence`, `INFO memory`, `CONFIG GET maxmemory maxmemory-policy`를 확인한다. 세션 키와 비밀번호를 출력하지 않는다.
- Redis가 정상으로 돌아올 때까지 앱을 재시작할 필요는 없다. 연결 단절 시 명령은 즉시 거절되고, 응답 없는 연결은 명령 제한 2초에 걸린다. 재연결 대기 상한 1초, TCP 연결 제한 500ms를 적용한다. Redis PING 성공 뒤 10초 내 기존 로그인 사용자 조회가 200인지 확인한다. `/actuator/health`도 정상화되어야 한다.
- ShedLock은 유지한다. 응답이 없던 동안 요청된 락이 복구 후에도 유지될 수 있어, 짧은 스케줄러도 `lockAtMostFor` 1분과 다음 실행 주기만큼 늦을 수 있다. 락을 지우거나 락 없이 실행하면 정기결제 중복 위험이 있다. 아웃박스·진행률 반영 로그와 DLT 증가를 확인하고 필요한 경우 [메시징 재처리 절차](messaging.md)를 따른다.
- 재시작·롤링 배포 시 `/data`의 `redis_data` 이름 있는 볼륨을 보존한다. 첫 AOF 도입 배포는 기존 익명 볼륨과 별개로 시작하므로 기존 세션과 DB 미반영 진행률이 사라질 수 있다. 운영 중 Redis 재생성 전에 영향을 알린다.
- 메모리 상한(256MiB) 또는 디스크 부족으로 쓰기 실패가 발생하면 용량과 AOF 상태를 확인한다. `noeviction`을 바꾸거나 세션·락을 일괄 삭제해서 공간을 확보하지 않는다. 메모리 여유와 디스크 공간을 복구한 뒤 정상 쓰기와 스케줄러 실행을 확인한다.

### AOF 파일 손상이 발생한 경우

1. Redis 로그의 AOF 파일명과 실패 시각을 기록한다. 디스크 공간·파일 접근권한 문제부터 확인한다. Redis가 재기동을 반복하면 운영자 승인 후 해당 컨테이너만 중지하며, 원본 볼륨은 제거하지 않는다.
2. `docker inspect --format '{{range .Mounts}}{{if eq .Destination "/data"}}{{.Name}}{{end}}{{end}}' ott-redis`로 실제 볼륨명을 확인한다. Redis를 정지한 상태에서 원본은 읽기 전용으로 마운트하고, `appendonlydir` 전체(매니페스트·base·incremental)를 별도 보호된 복구용 볼륨에 복사한다. 원본 파일 한 개만 복사하면 다중 파일 AOF를 복구할 수 없다.
3. 운영과 동일한 Redis 이미지 다이제스트로 네트워크 없는 임시 컨테이너를 띄워 복구 사본을 쓰기 가능한 `/data` 마운트로 연결한다. 검사 도구는 `--fix` 없는 검사도 쓰기 가능한 파일을 요구한다(E2E에서 읽기 전용 마운트는 실패하고 복구 사본은 정상 판정). `redis-check-aof /data/appendonlydir/appendonly.aof.manifest`로 검사한다. 잘못된 끝부분 절단이 필요하고 유실 범위를 승인받았을 때에만 복구 사본에 `redis-check-aof --fix /data/appendonlydir/appendonly.aof.manifest`를 실행한다. 원본은 보존한다.
4. 복구 사본을 네트워크 격리된 Redis에서 같은 비루트 사용자(`999:1000`)와 AOF 설정으로 기동해 `PING`, `INFO persistence`, 테스트 쓰기 및 재기동을 확인한다. 원본보다 오래된 데이터 복원은 세션·락·멱등 마킹까지 되돌릴 수 있으므로 영향 범위를 확인한 뒤 복구 볼륨으로 전환한다. 무결한 사본이 없다면 새 볼륨에서 세션 초기화와 마지막 DB 반영 위치로 복구하는 방안을 운영자가 승인한다.
5. 실제 서비스에서 기존 로그인·진행률·스케줄러·결제 DLT와 헬스를 검증한다. 보호된 원본 및 복구 사본의 보존 기간을 관리한다.

롤백은 이전 앱 이미지 다이제스트와 이전 Compose 설정으로 정상 배포 절차를 따른다. AOF를 끄고 익명 볼륨으로 되돌리면 세션과 미반영 진행률이 유실될 수 있으므로 기존 `redis_data` 볼륨은 보존한다.
