# 일회성 마이그레이션 컨테이너 — docker-compose.prod.yml 의 migrate 서비스가 이 이미지를 쓴다.
#
# 앱 컨테이너는 내장 Flyway 를 끄고(SPRING_FLYWAY_ENABLED=false) 스키마 소유 계정의 자격
# 증명을 갖지 않는다. 마이그레이션은 배포 스크립트가 이 컨테이너를 한 번 띄워 실행하고
# 끝나면 지운다. 배경과 결정은 docs/adr/0013-migrate-outside-app.md.
#
# 빌드 컨텍스트는 저장소 루트이고, 옆의 Dockerfile.dockerignore 가 마이그레이션 폴더와
# 콜백 파일만 남긴다(BuildKit 이 Dockerfile 이름 옆의 ignore 파일을 우선 쓴다):
#   docker build -f migrate/Dockerfile -t ott-migrate:clean .
#
# 버전은 backend/build.gradle 의 flyway-core 와 같게 둔다. 체크섬 계산과 이력 테이블
# 형식이 앱 내장 Flyway 로 만든 DB 와 맞아야 하므로, 둘은 함께 올린다.
FROM flyway/flyway:10.22.0@sha256:43592cc125eb0594d9b013e8dced2fa67d473c091abaa5dec03b22f49e682949

# 마이그레이션은 앱 이미지의 classpath:db/migration 과 같은 파일이다(같은 커밋에서 빌드).
COPY backend/src/main/resources/db/migration/ /flyway/sql/
# 콜백은 앱 classpath 밖에 둔다. 앱의 내장 Flyway(테스트·개발 스택)는 이 파일을 보지 않는다.
COPY migrate/callbacks/ /flyway/callbacks/

# 앱 설정(application-prod.yml 의 spring.flyway.*)과 같은 값. 실행 방법과 무관하게 같게
# 돌도록 compose 가 아니라 이미지에 둔다. 접속 정보만 compose 가 넣는다.
#   TRANSACTIONAL_LOCK=false : CREATE INDEX CONCURRENTLY 마이그레이션이 이력 테이블 잠금과
#                              서로를 기다려 멈추는 것을 막는다(앱 설정 주석과 같은 이유).
#   CONNECT_RETRIES(_INTERVAL): 배포 스크립트가 postgres 를 막 재생성한 직후에 실행될 수 있어
#                              접속을 재시도한다. 간격 상한 5초 × 10회 ≈ 최대 40초. 상한을 두지
#                              않으면 기본 간격 상한(120초)까지 늘어나, 비밀번호가 틀린 것 같은
#                              진짜 실패도 배포를 10분 넘게 붙잡는다.
#   REDGATE_DISABLE_TELEMETRY: 사용 통계 전송을 끈다. migrate 는 internal 망(data)에만 붙어
#                              어차피 나가지 못하지만, 시도 자체를 하지 않게 한다.
ENV FLYWAY_LOCATIONS=filesystem:/flyway/sql,filesystem:/flyway/callbacks \
    FLYWAY_BASELINE_ON_MIGRATE=true \
    FLYWAY_OUT_OF_ORDER=false \
    FLYWAY_POSTGRESQL_TRANSACTIONAL_LOCK=false \
    FLYWAY_CONNECT_RETRIES=10 \
    FLYWAY_CONNECT_RETRIES_INTERVAL=5 \
    REDGATE_DISABLE_TELEMETRY=true

# PostgreSQL 이외의 JDBC 드라이버를 지운다. 베이스는 Cassandra·GCP·Snowflake·Oracle 등 드라이버를
# 전부 싣고 있고, 이 컨테이너는 그중 postgresql-*.jar 하나만 쓴다. 수정판이 있는 CRITICAL 이
# 실제로 여기서 나왔다(Cassandra 드라이버가 끌고 온 netty-handler 4.1.94, CVE-2026-75595).
# 베이스의 아래 레이어에는 파일이 남지만, 컨테이너와 이미지 스캔이 보는 파일시스템에서는 사라진다.
RUN find /flyway/drivers -mindepth 1 -maxdepth 1 ! -name 'postgresql-*.jar' -exec rm -rf {} + \
 && ls /flyway/drivers/postgresql-*.jar

# 베이스 이미지는 USER 가 없어 root 로 돈다. 쓰는 곳은 JVM 의 /tmp 뿐이고 compose 가
# tmpfs 로 연다.
USER 10001:10001

# 업데이트 확인은 환경변수로 끌 수 없고 명령행 인자로만 끈다(flyway-commandline 10.22.0 의
# CommandLineArguments 에만 있다).
ENTRYPOINT ["flyway", "-skipCheckForUpdate"]
CMD ["migrate"]
