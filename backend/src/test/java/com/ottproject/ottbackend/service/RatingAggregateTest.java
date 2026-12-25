package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.verify;

import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.repository.MyBatisSliceTestSupport;
import com.ottproject.ottbackend.repository.UserRepository;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 별점을 쓰면 작품의 평균과 개수가 맞게 저장되는지 확인한다 (실제 PostgreSQL, 실제 커밋)
 *
 * - 별점은 JPA 로 쓰고 집계는 MyBatis 로 읽는다. 쓰기가 DB 에 나간 뒤에 읽는지는 목으로 볼 수 없다.
 * - 동시에 들어온 별점이 서로를 빼고 집계되는 것도 실제 트랜잭션 두 개가 있어야 드러난다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 컨테이너 URL 을 쓰기 위해 자동 대체를 끈다
@Import({MyBatisSliceTestSupport.class, RatingService.class})
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그. 컨테이너를 띄우는 값이 비싸서 편집 직후 되먹임용 실행에서는 뺀다.
@TestPropertySource(
        properties = {
            "spring.flyway.enabled=true",
            "spring.jpa.hibernate.ddl-auto=validate",
            "spring.jpa.properties.hibernate.session_factory.interceptor=com.ottproject.ottbackend.repository.SliceAuditTimestampInterceptor"
        })
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 서비스가 자기 트랜잭션으로 실제 커밋하게 한다
class RatingAggregateTest {

    @Container
    @SuppressWarnings("resource") // 컨테이너 수명은 Testcontainers 가 관리한다
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @MockitoBean
    private AnimeCacheService animeCacheService; // Redis 없이 무효화 호출만 본다

    @Autowired
    private RatingService ratingService;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private Long animeId;

    @BeforeEach
    void setUp() {
        animeId = jdbc.queryForObject("select min(id) from anime", Long.class);
        jdbc.update("delete from ratings");
        jdbc.update("delete from users where email like 'rater%'");
    }

    @Test
    @DisplayName("별점을 고치거나 지우면 평균과 개수가 바로 바뀐다")
    void aggregatesFollowUpdateAndDelete() {
        Long userId = rater(1);

        ratingService.createOrUpdateRating(userId, animeId, 5.0);
        assertAggregates(5.0, 1);

        ratingService.createOrUpdateRating(userId, animeId, 1.0);
        assertAggregates(1.0, 1);

        ratingService.deleteMyRating(userId, animeId);
        assertAggregates(null, 0);
    }

    @Test
    @DisplayName("별점은 외부 점수를 덮지 않고, 상세 캐시를 비운다")
    void keepsExternalScore() {
        jdbc.update("update anime set external_score = 8.7 where id = ?", animeId);

        ratingService.createOrUpdateRating(rater(1), animeId, 5.0);

        assertAggregates(5.0, 1);
        assertThat(jdbc.queryForObject("select external_score from anime where id = ?", Double.class, animeId))
                .isEqualTo(8.7);
        verify(animeCacheService).evictDetail(animeId);
    }

    @Test
    @DisplayName("아직 커밋되지 않은 별점이 있으면 그 커밋을 기다렸다가 함께 집계한다")
    void waitsForUncommittedRating() throws Exception {
        Long first = rater(1);
        Long second = rater(2);
        CountDownLatch firstRated = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(2)) {
            Future<?> holding =
                    executor.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
                        ratingService.createOrUpdateRating(first, animeId, 5.0);
                        firstRated.countDown();
                        await().atMost(Duration.ofSeconds(20)).until(this::someoneWaitsForLock);
                    }));
            assertThat(firstRated.await(20, TimeUnit.SECONDS)).isTrue();
            Future<?> waiting = executor.submit(() -> ratingService.createOrUpdateRating(second, animeId, 2.0));

            holding.get(30, TimeUnit.SECONDS);
            waiting.get(30, TimeUnit.SECONDS);
        }

        assertAggregates(3.5, 2);
    }

    @Test
    @DisplayName("여러 사용자가 한꺼번에 별점을 줘도 모두 저장되고 모두 집계된다")
    void countsAllConcurrentRatings() throws Exception {
        List<Long> raters = new ArrayList<>();
        for (int i = 0; i < 8; i++) raters.add(rater(i));
        CountDownLatch start = new CountDownLatch(1);

        try (var executor = Executors.newFixedThreadPool(raters.size())) {
            List<Future<?>> results = new ArrayList<>();
            for (Long userId : raters) {
                results.add(executor.submit(() -> {
                    start.await();
                    ratingService.createOrUpdateRating(userId, animeId, 4.0);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) result.get(30, TimeUnit.SECONDS); // 교착이면 여기서 예외가 난다
        }

        assertAggregates(4.0, raters.size());
    }

    private Long rater(int number) {
        return userRepository
                .save(User.createLocalUser("rater" + number + "@example.com", "encoded", "별점" + number))
                .getId();
    }

    private boolean someoneWaitsForLock() {
        return jdbc.queryForObject(
                        "select count(*) from pg_stat_activity where datname = current_database() and wait_event_type = 'Lock'",
                        Integer.class)
                > 0;
    }

    private void assertAggregates(Double rating, int count) {
        var anime = jdbc.queryForMap("select rating, rating_count from anime where id = ?", animeId);
        assertThat(anime.get("rating")).isEqualTo(rating);
        assertThat(((Number) anime.get("rating_count")).intValue()).isEqualTo(count);
    }
}
