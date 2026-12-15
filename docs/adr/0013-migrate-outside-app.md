# 0013. DB 마이그레이션은 앱이 아니라 일회성 migrate 컨테이너가 한다

- 상태: 채택 (2026-12-15)
- 관련: `migrate/Dockerfile`, `migrate/callbacks/afterMigrate.sql`, `docker-compose.prod.yml`
  (`migrate`·`app`·`redis`·`frontend`·`postgres`), `docker-compose.netlock.yml`, `deploy-rolling.ps1`,
  `deploy.ps1`, `security/check-db-privileges.ps1`, `.github/workflows/ci.yml`·`cd.yml`,
  [0002](0002-rolling-deploy-sequential.md), [0005](0005-kafka-no-auth.md),
  [0010](0010-ci-hands-digest-to-cd.md)

## 배경

2026-07-18 에 런타임 계정을 분리했다. 앱은 `ott_app`(DML 만, `public` 에 CREATE 없음)으로 붙고
마이그레이션만 `root`(슈퍼유저)로 돈다. 운영 DB 의 권한은 그 설계와 일치했다 — 테이블 47·시퀀스
37 전부 `root` 소유, `ott_app` 은 SELECT/INSERT/UPDATE/DELETE 와 시퀀스 USAGE,SELECT 뿐이고,
런타임에 `root` 로 붙어 있는 커넥션은 없었다(앱 내장 Flyway 커넥션은 기동 뒤 닫힌다).

그런데 운영 조합(base+prod+netlock+ha+monitoring)에서 컨테이너 환경변수를 비교해 보니(값은
출력하지 않고 postgres 의 `POSTGRES_PASSWORD` 와 같은지만 봤다) 분리가 침해 시점에는 의미가
없었다.

| 컨테이너 | 슈퍼유저 비밀번호를 가진 키 | 이유 |
|---|---|---|
| `ott-app`, `ott-app-2` | `SPRING_FLYWAY_PASSWORD`, `DB_PASSWORD` | 앱 내장 Flyway 가 `root` 로 마이그레이션 |
| `ott-redis` | `DB_PASSWORD` | `env_file: .env` (필요한 것은 compose 보간용 `REDIS_PASSWORD` 하나) |
| `ott-frontend` | `DB_PASSWORD` | base 의 `env_file: .env` (코드는 비밀을 하나도 읽지 않는다) |

`.env` 전체(결제·OAuth 비밀 포함)가 redis·frontend·postgres 에 들어가 있었고, `pg_hba` 에
`host all all all scram-sha-256` 이 있어 data 망의 어느 컨테이너든 비밀번호만 있으면 `root` 로
붙는다. 즉 앱의 원격 코드 실행 하나, 혹은 2026-06 처럼 프론트 침해 하나로 클러스터 전체가
넘어가는 구조였다. 런타임 계정의 권한을 줄인 것이 그 경로를 막지 못했다.

## 결정

**마이그레이션을 앱 밖의 일회성 컨테이너로 옮기고, 슈퍼유저 비밀번호를 postgres 와 그
컨테이너에만 둔다.**

- `migrate` 이미지: `flyway/flyway:10.22.0`(digest 고정, 앱의 `flyway-core` 와 같은 버전)에
  같은 커밋의 `db/migration` 을 담는다. 위치·baseline-on-migrate·out-of-order·
  `postgresql.transactional-lock=false` 는 앱 설정과 같은 값을 이미지에 둔다. 비root,
  read_only, `cap_drop: ALL`, no-new-privileges, 상한, 로그 회전은 다른 서비스와 같다.
  CI 가 앱과 같은 커밋으로 빌드 → Trivy → push → digest 아티팩트를 올리고, CD 는 0010 대로 그
  digest 를 `MIGRATE_IMAGE` 로 넘긴다.
- `migrate` 서비스(`profiles: [migrate]`)는 `env_file` 없이 `FLYWAY_URL/USER/PASSWORD` 와 런타임
  계정 이름만 받는다. 망은 `data` 하나(internal)다.
- 앱: `SPRING_FLYWAY_ENABLED=false`, `SPRING_FLYWAY_*` 자격 증명 삭제, `DB_PASSWORD=""` 로
  `.env` 값을 덮는다. 런타임 계정은 `${DB_APP_USERNAME:?}`·`${DB_APP_PASSWORD:?}` 로 필수가 되어
  `root` 폴백이 사라졌다.
- redis·frontend·postgres: `env_file: !reset []`. postgres 는 `POSTGRES_*` 와 initdb 가 읽는
  `DB_APP_USERNAME/PASSWORD` 만 받는다. base `docker-compose.yml` 은 개발 스택과 같이 쓰므로
  건드리지 않았다.
- `flyway_schema_history` 쓰기 회수: initdb 의 기본 권한이 이 테이블에도 SIUD 를 붙인다.
  이 테이블은 initdb 뒤 첫 마이그레이션이 만들고 기본 권한은 특정 테이블을 뺄 수 없으므로,
  initdb 가 아니라 migrate 의 `afterMigrate` 콜백이 매 실행 끝에 회수한다(이미 회수됐으면
  아무것도 바뀌지 않는다). 콜백은 앱 classpath 밖이라 테스트·개발 스택의 내장 Flyway 는 보지 않는다.
- 배포 순서: postgres 를 포함한 비백엔드 `up` → `docker compose <파일 세트> --profile migrate run
  --rm migrate` → 백엔드 drain·교체. 종료 코드가 0 이 아니면 throw 한다.
- 불변식(`check-db-privileges.ps1`): postgres 를 뺀 실행 컨테이너의 환경변수 값 중
  `POSTGRES_PASSWORD` 와 같은 것이 없어야 하고(키 이름만 보고), 앱 인스턴스의
  `SPRING_FLYWAY_ENABLED` 는 정확히 `false` 여야 한다.

### 확인한 것 (2026-12-15, `ott-e2e` 일회용 스택)

- 빈 DB 에 migrate 이미지 실행: 64개 적용(파일 65개 중 1개는 `.sql.conf`), 콜백 실행 뒤
  `ott_app` 의 이력 테이블 INSERT/UPDATE/DELETE = false, SELECT = true.
- 체크섬 호환은 양방향이다. 앱 내장 Flyway 로 만든 DB 에 `flyway validate` 통과, 이어서
  `migrate` 는 "up to date". 반대로 CLI 로 만든 DB 를 앱 내장 Flyway 가 "validated 64".
  일부 파일이 CRLF 인 윈도우 체크아웃(`core.autocrlf=true`)으로 빌드한 이미지로 확인했다.
- 앱(현재 운영 이미지)을 Flyway 를 끄고 `ott_app` 으로 붙이면 `ddl-auto: validate` 로 기동한다.
- 불변식은 위반 상태(redis 에 슈퍼유저 비밀번호를 넣음 / 앱의 Flyway 를 켬)에서 각각 실패하고,
  정상 상태에서 통과한다. 실패 메시지는 키 이름(`ott-e2e-redis: LEAK_TEST`)만 담는다.
- 잘못된 비밀번호로 실행하면 접속 재시도(간격 상한 5초 × 10회) 뒤 약 44초에 exit 1 이고,
  배포 스크립트와 같은 두 줄이 throw 한다.

## 대안

### 1. 앱 이미지를 "migrate 모드"로 한 번 더 띄운다 — 기각

같은 이미지를 `spring.main.web-application-type=none` 같은 프로파일로 띄워 내장 Flyway 만
돌리고 종료하는 안. 이미지가 하나라 체크섬 호환이 구조적으로 보장되고 CI 잡이 늘지 않는다.

기각한 이유:

- **앱 코드 경로에 "슈퍼유저 자격 증명을 받는 모드" 가 생긴다.** 이 ADR 이 닫으려는 것이
  "앱 + root 자격 증명" 조합인데, 그 조합을 프로파일 하나로 되살리는 셈이다. 설정 실수 한 번이면
  일반 인스턴스가 그 모드로 뜬다.
- root 자격 증명을 쥔 프로세스의 공격 표면이 앱 의존성 전체(웹·Kafka·Redis·결제 클라이언트)가
  된다. Flyway CLI 이미지는 SQL 파일과 JDBC 드라이버만 쓴다.
- Spring 컨텍스트를 띄우려면 Kafka·Redis·RabbitMQ 설정을 끄거나 채워야 한다. 기동도 길다
  (e2e 실측: 앱 기동 약 18초, Flyway CLI 의 64개 적용 실행 시간 1.85초).

포기한 것: 이미지가 둘이라 Flyway 버전을 `backend/build.gradle` 과 손으로 맞춰야 한다.
Dependabot 은 migrate 베이스의 digest 만 올리고 버전은 막아 두었다. 체크섬 호환은 위
"확인한 것" 으로 실측했다.

### 2. 스키마 소유권을 비슈퍼유저 전용 롤로 옮긴다 — 보류 (다음 단계)

PLATFORM 4절은 마이그레이션 계정을 슈퍼유저가 아니라 스키마를 소유하는 전용 롤로 두라고 한다.
지금 migrate 는 여전히 `root` 로 붙는다. 이 ADR 이 줄인 것은 "슈퍼유저 비밀번호가 상주하는
곳" 이지 "마이그레이션 계정의 권한" 이 아니다.

이번에 같이 하지 않은 이유: 소유권 이전은 테이블 47·시퀀스 37 의 `ALTER ... OWNER`, 기본 권한
(`FOR ROLE root` → 새 롤) 재설정, `CREATE EXTENSION pg_trgm`(V2025_08_22, trusted 확장이라
DB CREATE 권한으로 가능) 확인, 백업·복구 훈련 절차의 계정 변경이 함께 움직이는 운영 DB 변경이다.
이 ADR 의 변경(배포 경로)과 묶으면 실패 시 원인을 가르기 어렵다. 이 ADR 이 먼저 들어가면 그
변경은 migrate 서비스의 `FLYWAY_USER/PASSWORD` 두 줄과 DB 쪽 작업으로 좁혀진다.

### 3. `.env` 를 서비스별 파일로 쪼갠다 — 채택하지 않음

`env_file` 을 서비스마다 다른 파일로 두는 안. 비밀 원본이 `.env.enc` 하나(SOPS)라 CD 의 복호화와
`.env.enc` 관리가 서비스 수만큼 늘어난다. 지금 `.env` 가 필요 없는 서비스는 아예 받지 않게 하는
것(`!reset`)으로 같은 효과를 낸다. app 은 여전히 `.env` 전체를 받지만, 그 안의 슈퍼유저 비밀번호는
`DB_PASSWORD=""` 로 덮고 불변식이 값으로 확인한다.

## 결과

- 롤링 순서는 0002·0011 그대로이고 그 앞에 마이그레이션 단계가 하나 생겼다. 마이그레이션이
  끝난 뒤 첫 drain 까지는 **구버전 백엔드가 새 스키마 위에서 돈다.** 예전(새 인스턴스가 기동하며
  마이그레이션)에도 두 번째 인스턴스는 같은 상황이었으므로 하위 호환(expand/contract) 요구는
  새로 생긴 것이 아니다. 다만 이제는 두 인스턴스 모두 그 구간을 지난다.
- 마이그레이션이 실패하면 어느 인스턴스도 drain·교체되지 않은 채 배포가 멈춘다. 예전에는 첫
  인스턴스가 기동하다 실패해 health 대기(180초)를 다 쓰고서야 멈췄다. Flyway 는 PostgreSQL 에서
  마이그레이션 하나를 트랜잭션으로 감싸므로 실패한 파일은 되돌려지고, 그 앞까지 적용된 파일은
  남는다(`[non-transactional]` 표시가 붙은 `CONCURRENTLY` 파일은 예외).
- **이 변경을 처음 배포할 때 redis·frontend·postgres 가 재생성된다**(환경변수가 바뀌므로).
  Redis 는 영속화가 꺼져 있어 전원 로그아웃되고 DB 에 아직 안 내려간 시청 진행률이 사라진다.
  postgres 재생성 동안 앱 커넥션이 끊겼다 다시 붙는다. 실사용자가 없는 전제(CLAUDE.md)에서
  받아들인다.
- `cd.yml` 은 digest 5개를 요구한다. 이 변경 이전 CI 실행의 `ci_run_id` 로 되돌리는 롤백은
  `image-digest-ott-migrate` 가 없어 실패한다. 그 릴리스로는 revert 커밋 → CI → CD 로 간다.
- `docker-compose.netlock.yml` 은 이제 prod.yml 없이 쓸 수 없다(`migrate` 에 이미지가 없다는
  오류). 배포 스크립트는 항상 둘을 함께 쓴다.

### 열린 문제: ADR 0005 의 전제

0005 는 Kafka 무인증의 근거를 "data 망에 접근하는 주체는 백엔드뿐" 에 두고, "data 망에 백엔드
외의 주체가 들어올 때" 를 재검토 조건으로 적었다. migrate 는 배포 중 수십 초 동안 data 망에
붙는다. 이 컨테이너는 우리가 빌드한 이미지로 외부 입력 없이 SQL 만 실행하고, 이미 Kafka 보다
강한 자격 증명(슈퍼유저)을 쥐고 있어 Kafka 접근이 침해 범위를 넓히지는 않는다고 본다. 그래도
0005 의 문구상 조건에 해당하므로, (a) 그 판단을 담아 0005 를 대체하는 ADR 을 쓰거나 (b) migrate 를
postgres 와만 공유하는 별도 internal 망에 두는 것 중 하나를 정해야 한다. 이 ADR 은 data 망을
그대로 쓴다.

## 재검토 조건

- 안 B(대안 2)를 적용할 때 — migrate 의 계정이 바뀌고 이 ADR 의 "슈퍼유저 비밀번호는 postgres 와
  migrate 에만" 이 "postgres 에만" 으로 좁혀진다
- 앱의 Flyway 버전(`backend/build.gradle`)을 올릴 때 — `migrate/Dockerfile` 의 태그와 digest 를 함께
  올리고 체크섬 호환을 다시 확인한다
- 비가역 마이그레이션(컬럼 DROP/RENAME)이 필요해질 때 — 지금 순서는 구버전 인스턴스가 새 스키마를
  보는 구간을 전제한다
