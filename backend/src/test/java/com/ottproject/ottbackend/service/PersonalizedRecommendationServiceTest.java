package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.ottproject.ottbackend.config.RedisConfig;
import com.ottproject.ottbackend.controller.AnimeController;
import com.ottproject.ottbackend.dto.AnimeListDto;
import com.ottproject.ottbackend.repository.MyBatisSliceTestSupport;
import com.ottproject.ottbackend.util.SecurityUtil;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 개인화 추천과 24시간 인기 순위 (실제 PostgreSQL + Redis)
 *
 * - 추천 서비스는 조회 오류를 삼키고 인기작으로 대신하므로, SQL 이 틀려도 화면은 정상처럼 보인다.
 *   그래서 목이 아니라 실제 DB 로 결과를 확인한다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 컨테이너 URL 을 쓰기 위해 자동 대체를 끈다
@Import({
    MyBatisSliceTestSupport.class,
    AnimeQueryService.class,
    PersonalizedRecommendationService.class,
    AnimeController.class,
    PersonalizedRecommendationServiceTest.RedisSupport.class
})
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그
@TestPropertySource(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 픽스처를 JdbcTemplate 으로 커밋하고 조회한다
class PersonalizedRecommendationServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-02T12:30:00Z");

    @Container
    @SuppressWarnings("resource") // 컨테이너 수명은 Testcontainers 가 관리한다
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15");

    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
    }

    @TestConfiguration
    static class RedisSupport {
        @Bean
        LettuceConnectionFactory redisConnectionFactory() {
            return new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        }

        @Bean
        RedisTemplate<String, Object> redisTemplate(RedisConnectionFactory connectionFactory) {
            return new RedisConfig().redisTemplate(connectionFactory); // 운영과 같은 직렬화로 저장하고 읽는다
        }
    }

    @MockitoBean
    private Clock clock;

    @MockitoBean
    private SecurityUtil securityUtil;

    @MockitoBean
    private AnimeCacheService animeCacheService;

    @MockitoBean
    private FavoriteAnimeService favoriteAnimeService;

    @Autowired
    private PersonalizedRecommendationService service;

    @Autowired
    private AnimeController controller;

    @Autowired
    private RedisTemplate<String, Object> redis;

    @Autowired
    private JdbcTemplate jdbc;

    private Long userId;
    private Long actionTag;
    private Long dailyTag;

    @BeforeEach
    void setUp() {
        redis.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        at(NOW);
        jdbc.update("update anime set is_active = false");
        jdbc.update("delete from anime where title like '추천작%'");
        jdbc.update("delete from users where email = 'viewer@example.com'");
        jdbc.update("delete from tags where name in ('추천-액션', '추천-일상')");
        userId = jdbc.queryForObject(
                "insert into users (email, password, name) values ('viewer@example.com', 'encoded', '시청자') returning id",
                Long.class);
        actionTag = tag("추천-액션");
        dailyTag = tag("추천-일상");
    }

    @Test
    @DisplayName("본 작품의 태그로 추천하고 이미 본 작품은 뺀다")
    void recommendsByWatchedTagsWithoutWatched() {
        Long watched = anime("추천작 본 것", 9.0, false, actionTag);
        Long sameTag = anime("추천작 같은 태그", 7.0, false, actionTag);
        anime("추천작 인기", 9.9, true, dailyTag);
        watch(watched);

        assertThat(recommend(20)).containsExactly(sameTag);
    }

    @Test
    @DisplayName("본 작품이 평점 상위를 다 차지해도 요청한 개수만큼 추천한다")
    void fillsRequestedSizeAfterExcludingWatched() {
        LongStream.range(0, 45).forEach(i -> watch(anime("추천작 본 것 " + i, 9.0, false, actionTag)));
        LongStream.range(0, 25).forEach(i -> anime("추천작 안 본 것 " + i, 5.0, false, actionTag));

        assertThat(recommend(20)).hasSize(20);
    }

    @Test
    @DisplayName("같은 태그의 작품을 모두 봤으면 안 본 인기작을 추천한다")
    void fallsBackToUnwatchedPopular() {
        watch(anime("추천작 본 것", 9.0, true, actionTag));
        Long popular = anime("추천작 인기", 8.0, true, dailyTag);

        assertThat(recommend(20)).containsExactly(popular);
    }

    @Test
    @DisplayName("6개를 받은 뒤 20개를 요청하면 20개를 준다")
    void cacheIsSeparatedBySize() {
        favorite(anime("추천작 찜", 9.0, false, actionTag));
        LongStream.range(0, 25).forEach(i -> anime("추천작 " + i, 5.0, false, actionTag));

        assertThat(recommend(6)).hasSize(6);
        assertThat(recommend(20)).hasSize(20);
        assertThat(recommend(20)).as("캐시에서 읽어도 같다").hasSize(20);
    }

    @Test
    @DisplayName("캐시된 추천에 있던 작품도 숨기면 바로 빠진다")
    void hiddenAnimeLeavesCachedRecommendations() {
        Long favorite = anime("추천작 찜", 9.0, false, actionTag);
        Long other = anime("추천작 다른 것", 8.0, false, actionTag);
        favorite(favorite);
        assertThat(recommend(20)).containsExactly(favorite, other);

        jdbc.update("update anime set is_active = false where id = ?", other);

        assertThat(recommend(20)).containsExactly(favorite);
    }

    @Test
    @DisplayName("방금 재생한 작품은 진행률이 DB 에 반영되기 전에도 빠지고, 전에 본 작품도 계속 빠진다")
    void justPlayedAnimeIsExcludedTogetherWithOlderOnes() {
        Long before = anime("추천작 전에 본 것", 9.0, false, actionTag);
        Long justPlayed = anime("추천작 방금 본 것", 8.0, false, actionTag);
        Long left = anime("추천작 남은 것", 7.0, false, actionTag);
        watch(before);
        assertThat(recommend(20)).containsExactly(justPlayed, left);

        service.recordUserActivity(userId, justPlayed, "view");

        assertThat(recommend(20)).containsExactly(left);
    }

    @Test
    @DisplayName("평점이 없는 작품이 섞여 있어도 취향 추천이 나온다")
    void unratedAnimeDoesNotBreakRecommendations() {
        Long favorite = anime("추천작 찜", 9.0, false, actionTag);
        Long unrated = anime("추천작 평점 없음", null, false, actionTag);
        anime("추천작 인기", 9.9, true, dailyTag);
        favorite(favorite);

        assertThat(recommend(20)).containsExactly(favorite, unrated);
    }

    @Test
    @DisplayName("태그가 같으면 회원 별점과 외부 점수의 절반을 견줘 평점순으로 추천한다")
    void ordersSameTagByRatingOrExternalScore() {
        Long favorite = anime("추천작 찜", 9.8, false, actionTag);
        Long rated = anime("추천작 회원 별점", null, false, actionTag);
        jdbc.update("update anime set rating = 4.0, rating_count = 1 where id = ?", rated);
        Long external = anime("추천작 외부 점수", 9.0, false, actionTag);
        favorite(favorite);

        assertThat(recommend(20)).containsExactly(favorite, external, rated);
    }

    @Test
    @DisplayName("인기 순위는 최근 24시간의 활동만 센다")
    void trendingCountsOnlyLast24Hours() {
        Long old = anime("추천작 어제", 5.0, false, actionTag);
        Long steady = anime("추천작 꾸준함", 5.0, false, actionTag);
        Long recent = anime("추천작 방금", 5.0, false, actionTag);

        at(NOW.minus(Duration.ofHours(25)));
        LongStream.range(0, 5).forEach(i -> service.recordUserActivity(userId, old, "view"));
        at(NOW.minus(Duration.ofHours(20)));
        LongStream.range(0, 2).forEach(i -> service.recordUserActivity(userId, steady, "view"));
        at(NOW);
        service.recordUserActivity(userId, steady, "view");
        LongStream.range(0, 2).forEach(i -> service.recordUserActivity(userId, recent, "view"));

        assertThat(controller.getTrending24h(10))
                .extracting(AnimeListDto::getAniId)
                .containsExactly(steady, recent);
    }

    private void at(Instant now) {
        when(clock.millis()).thenReturn(now.toEpochMilli());
    }

    private List<Long> recommend(int size) {
        return service.getPersonalizedRecommendations(userId, size).stream()
                .map(AnimeListDto::getAniId)
                .toList();
    }

    private Long tag(String name) {
        return jdbc.queryForObject("insert into tags (name) values (?) returning id", Long.class, name);
    }

    private Long anime(String title, Double externalScore, boolean popular, Long tagId) {
        Long id = jdbc.queryForObject(
                "insert into anime (title, status, age_rating, external_score, is_popular, is_active, is_exclusive, is_new,"
                        + " is_completed, is_subtitle, is_dub, is_simulcast)"
                        + " values (?, 'ONGOING', '전체 이용가', ?, ?, true, false, false, false, true, false, false)"
                        + " returning id",
                Long.class,
                title,
                externalScore,
                popular);
        jdbc.update("insert into anime_tags (anime_id, tag_id) values (?, ?)", id, tagId);
        return id;
    }

    private void favorite(Long animeId) {
        jdbc.update("insert into ani_favorites (user_id, ani_id, created_at) values (?, ?, now())", userId, animeId);
    }

    private void watch(Long animeId) {
        Long episodeId = jdbc.queryForObject(
                "insert into episodes (anime_id, episode_number, title, thumbnail_url, video_url)"
                        + " values (?, 1, '1화', '', '') returning id",
                Long.class,
                animeId);
        jdbc.update(
                "insert into episode_progress (user_id, episode_id, position_sec, duration_sec) values (?, ?, 60, 1440)",
                userId,
                episodeId);
    }
}
