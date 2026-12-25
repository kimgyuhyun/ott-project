package com.ottproject.ottbackend.repository;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 기존 구독의 결제 기준일이 마이그레이션에서 맞게 채워지는지 확인한다 (실제 PostgreSQL)
 *
 * - 운영처럼 데이터가 있는 DB 에 직전 버전까지 적용한 뒤 이어서 적용해 본다.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그
class BillingDayMigrationTest {

    private static final String BEFORE = "20261225220000";
    private static final String ADDED = "20261225230000";

    @Container
    @SuppressWarnings("resource") // 컨테이너 수명은 Testcontainers 가 관리한다
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15");

    private JdbcTemplate jdbc;

    @BeforeEach
    void migrateToPreviousVersion() {
        jdbc = new JdbcTemplate(
                new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));
        jdbc.execute("drop schema public cascade");
        jdbc.execute("create schema public");
        migrate(BEFORE);
    }

    @Test
    @DisplayName("재청구로만 이어져 말일로 당겨진 구독은 시작한 날짜로 되돌리고, 종료일과 다음 청구일은 그대로 둔다")
    void restoresStartDayOfUnbrokenSubscription() {
        Long renewed = subscription("2026-01-31T10:00", "2026-04-28T10:40");
        rebill(renewed, "20260228", 0, "SUCCEEDED");
        rebill(renewed, "20260328", 0, "SUCCEEDED");
        Long firstPeriod = subscription("2026-01-30T10:00", "2026-02-28T10:00");
        Long unclamped = subscription("2026-01-15T10:00", "2026-02-15T10:00");

        migrate(ADDED);

        assertThat(billingDay(renewed)).isEqualTo(31);
        assertThat(billingDay(firstPeriod)).isEqualTo(30);
        assertThat(billingDay(unclamped)).isEqualTo(15);
        assertThat(jdbc.queryForMap("select end_at, next_billing_at from subscriptions where id = ?", renewed)
                        .values())
                .allMatch(at -> at.toString().startsWith("2026-04-28 10:40"));
    }

    @Test
    @DisplayName("중간에 기간을 새로 셌거나 이어진 근거가 없는 구독은 지금 종료일의 날짜로 둔다")
    void keepsEndDayWithoutProof() {
        Long repaid = subscription("2026-01-31T10:00", "2026-04-28T15:00"); // 3/28 청구가 거절돼 그날 직접 결제했다
        rebill(repaid, "20260228", 0, "SUCCEEDED");
        rebill(repaid, "20260328", 0, "FAILED");
        Long retried = subscription("2026-01-31T10:00", "2026-03-28T13:00"); // 연체 뒤 재시도로 살아났다
        rebill(retried, "20260228", 0, "FAILED");
        rebill(retried, "20260228", 1, "SUCCEEDED");
        Long restarted = subscription("2026-01-31T10:00", "2026-06-29T10:00");
        rebill(restarted, "20260228", 0, "SUCCEEDED");
        Long othersProof = subscription("2026-01-31T10:00", "2026-03-28T10:00"); // 근거가 다른 구독의 것뿐이다
        rebill(othersProof * 10, "20260228", 0, "SUCCEEDED");

        migrate(ADDED);

        assertThat(billingDay(repaid)).isEqualTo(28);
        assertThat(billingDay(retried)).isEqualTo(28);
        assertThat(billingDay(restarted)).isEqualTo(29);
        assertThat(billingDay(othersProof)).isEqualTo(28);
    }

    @Test
    @DisplayName("빈 DB 에도 적용되고, 새 칸을 모르는 이전 버전이 구독을 만들고 연장할 수 있다")
    void previousVersionCanStillWrite() {
        migrate(ADDED);

        Long created = subscription("2026-12-31T10:00", "2027-01-31T10:00");
        jdbc.update(
                "update subscriptions set end_at = ? where id = ?", LocalDateTime.parse("2027-02-28T10:20"), created);

        assertThat(billingDay(created)).isNull();
    }

    private void migrate(String target) {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .configuration(Map.of("flyway.postgresql.transactional.lock", "false")) // 운영 설정과 같다
                .target(target)
                .load()
                .migrate();
    }

    private Long subscription(String start, String end) {
        Long userId = jdbc.queryForObject(
                "insert into users (email, password, name) values (gen_random_uuid() || '@example.com', 'encoded', '회원')"
                        + " returning id",
                Long.class);
        return jdbc.queryForObject(
                "insert into subscriptions (user_id, plan_id, status, start_at, end_at, next_billing_at, auto_renew,"
                        + " cancel_at_period_end)"
                        + " values (?, (select min(id) from plans where period_months = 1), 'ACTIVE', ?, ?, ?, true, false)"
                        + " returning id",
                Long.class,
                userId,
                LocalDateTime.parse(start),
                LocalDateTime.parse(end),
                LocalDateTime.parse(end));
    }

    private void rebill(Long subscriptionId, String cycle, int attempt, String status) {
        jdbc.update(
                "insert into payments (user_id, plan_id, provider, provider_session_id, price_amount, price_currency,"
                        + " status, created_at, updated_at)"
                        + " values ((select min(id) from users), (select min(id) from plans), 'IMPORT', ?, 9900, 'KRW', ?,"
                        + " now(), now())",
                "rebill_" + subscriptionId + "_" + cycle + "_" + attempt + "_1",
                status);
    }

    private Integer billingDay(Long id) {
        return jdbc.queryForObject("select billing_day from subscriptions where id = ?", Integer.class, id);
    }
}
