package com.ottproject.ottbackend.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 한 칸에 섞여 있던 외부 점수와 회원 별점이 마이그레이션에서 맞게 나뉘는지 확인한다 (실제 PostgreSQL)
 *
 * - 되돌릴 수 없는 UPDATE 라, 운영처럼 데이터가 있는 DB 에 직전 버전까지 적용한 뒤 이어서 적용해 본다.
 */
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그
class ExternalScoreMigrationTest {

    private static final String BEFORE = "20261225200000";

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
    @DisplayName("별점이 없는 작품의 점수는 10점 만점으로 옮기고 평점 없음이 된다")
    void movesExternalScore() {
        Long collected = anime("수집", 1L, 8.7, 120000);
        Long lowScore = anime("수집 낮은 점수", 2L, 4.6, 300);
        Long unscored = anime("수집 점수 없음", 3L, null, null);
        Long withdrawn = anime("별점을 지운 작품", 4L, 0.0, 0);
        Long beforeMalId = anime("mal_id 가 생기기 전에 수집", null, 7.9, 5000);
        Long demo = anime("데모", null, 4.5, 210);

        migrate("latest");

        assertScores(collected, null, 0, 8.7);
        assertScores(lowScore, null, 0, 4.6);
        assertScores(unscored, null, 0, null);
        assertScores(withdrawn, null, 0, null);
        assertScores(beforeMalId, null, 0, 7.9);
        assertScores(demo, null, 0, 9.0);
    }

    @Test
    @DisplayName("별점이 있는 작품은 별점으로 다시 계산하고 외부 점수는 비워 둔다")
    void recalculatesMemberRating() {
        Long rated = anime("별점 있음", 1L, 5.0, 1);
        Long stale = anime("집계가 어긋난 작품", 2L, 8.7, 120000);
        rate(rated, 5.0);
        rate(stale, 4.0);
        rate(stale, 3.0);

        migrate("latest");

        assertScores(rated, 5.0, 1, null);
        assertScores(stale, 3.5, 2, null);
    }

    @Test
    @DisplayName("빈 DB 에서 시작해도 데모 작품의 평점순이 그대로다")
    void keepsDemoOrder() {
        String demoOrder = "select id from anime order by %s desc, id desc";
        var before = jdbc.queryForList(demoOrder.formatted("rating"), Long.class);
        assertThat(before).isNotEmpty();

        migrate("latest");

        assertThat(jdbc.queryForList(demoOrder.formatted("coalesce(external_score, 0)"), Long.class))
                .isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from anime where rating is not null", Integer.class))
                .isZero();
    }

    @Test
    @DisplayName("새 칸을 모르는 이전 버전의 쓰기는 되지만, 10점 만점 점수를 rating 에 넣지는 못한다")
    void previousVersionCannotMixScoresAgain() {
        migrate("latest");

        Long rated = anime("이전 버전이 쓴 별점", 1L, 4.5, 1);
        jdbc.update("update anime set rating = 0.0, rating_count = 0 where id = ?", rated);

        assertThatThrownBy(() -> anime("이전 버전이 수집한 작품", 2L, 8.7, 120000))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_anime_rating_max_5");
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

    private Long anime(String title, Long malId, Double rating, Integer ratingCount) {
        return jdbc.queryForObject(
                "insert into anime (title, mal_id, status, age_rating, rating, rating_count, is_popular, is_active,"
                        + " is_exclusive, is_new, is_completed, is_subtitle, is_dub, is_simulcast)"
                        + " values (?, ?, 'ONGOING', '전체 이용가', ?, ?, false, true, false, false, false, true, false, false)"
                        + " returning id",
                Long.class,
                title,
                malId,
                rating,
                ratingCount);
    }

    private void rate(Long animeId, double score) {
        Long userId = jdbc.queryForObject(
                "insert into users (email, password, name) values (gen_random_uuid() || '@example.com', 'encoded', '회원')"
                        + " returning id",
                Long.class);
        jdbc.update("insert into ratings (user_id, ani_id, score) values (?, ?, ?)", userId, animeId, score);
    }

    private void assertScores(Long animeId, Double rating, int ratingCount, Double externalScore) {
        var row = jdbc.queryForMap("select rating, rating_count, external_score from anime where id = ?", animeId);
        assertThat(row)
                .containsEntry("rating", rating)
                .containsEntry("rating_count", ratingCount)
                .containsEntry("external_score", externalScore);
    }
}
