package com.ottproject.ottbackend.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.dto.AnimeListDto;
import com.ottproject.ottbackend.dto.SearchSuggestTitleDto;
import com.ottproject.ottbackend.mybatis.AnimeQueryMapper;
import com.ottproject.ottbackend.mybatis.SearchQueryMapper;
import com.ottproject.ottbackend.service.AnimeQueryService;
import java.util.List;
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
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 평점순은 회원 별점, 없으면 외부 점수의 절반으로 줄 세우고, 화면에는 회원 별점만 보낸다 (실제 PostgreSQL)
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 컨테이너 URL 을 쓰기 위해 자동 대체를 끈다
@Import({MyBatisSliceTestSupport.class, AnimeQueryService.class})
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그
@TestPropertySource(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"})
class RatingOrderQueryTest {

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

    @Autowired
    private AnimeQueryService animeQueryService;

    @Autowired
    private AnimeQueryMapper animeQueryMapper;

    @Autowired
    private SearchQueryMapper searchQueryMapper;

    @Autowired
    private JdbcTemplate jdbc;

    private Long unscored;
    private Long rated5;
    private Long external87;
    private Long rated4;
    private Long zeroRated;

    @BeforeEach
    void setUp() {
        jdbc.update("update anime set is_active = false");
        rated4 = anime("정렬 확인 4.0", 4.0, 9.9); // 회원 별점이 있으면 외부 점수는 보지 않는다
        external87 = anime("정렬 확인 외부 8.7", null, 8.7);
        rated5 = anime("정렬 확인 5.0", 5.0, null);
        unscored = anime("정렬 확인 없음", null, null);
        zeroRated = anime("정렬 확인 0점", 0.0, 7.0); // 0 은 별점이 없다는 뜻이다
    }

    @Test
    @DisplayName("목록·검색·자동완성·요일별이 모두 같은 평점순이고, 점수가 없는 작품은 맨 뒤다")
    void ordersByRatingThenExternalScore() {
        List<AnimeListDto> list = list(null, null, null);

        assertThat(ids(list)).containsExactly(rated5, external87, rated4, zeroRated, unscored);
        assertThat(ids(searchQueryMapper.searchAnimes("정렬 확인", null, null, null, "rating", 20, 0)))
                .isEqualTo(ids(list));
        assertThat(searchQueryMapper.suggestTitles("정렬 확인", 20))
                .extracting(SearchSuggestTitleDto::getTitle)
                .containsExactly("정렬 확인 5.0", "정렬 확인 외부 8.7", "정렬 확인 4.0", "정렬 확인 0점", "정렬 확인 없음");
        assertThat(ids(animeQueryService.getWeeklyByDay("월", 20))).isEqualTo(ids(list));
    }

    @Test
    @DisplayName("커서로 이어 읽어도 빠지거나 겹치지 않는다")
    void cursorFollowsSameOrder() {
        AnimeListDto last = list(null, null, null).get(1);

        assertThat(ids(list(null, last.getAniId(), last.getRatingOrder())))
                .containsExactly(rated4, zeroRated, unscored);
    }

    @Test
    @DisplayName("외부 점수만 있는 작품은 응답에 평점이 없고, 최소 평점 조건에도 걸리지 않는다")
    void doesNotExposeExternalScore() throws Exception {
        AnimeListDto unrated = list(null, null, null).get(1);

        assertThat(unrated.getRating()).isNull();
        assertThat(animeQueryService.detail(external87).getRating()).isNull();
        assertThat(new ObjectMapper().writeValueAsString(unrated)).doesNotContain("ratingOrder", "4.35", "8.7,");
        assertThat(ids(list(4.0, null, null))).containsExactly(rated5, rated4);
    }

    @Test
    @DisplayName("평점순 정렬은 평점순 인덱스를 쓴다")
    void usesRatingOrderIndex() {
        jdbc.execute("set local enable_seqscan = off"); // 행이 적어 순차 읽기를 고르는 것을 막고, 식이 맞는지만 본다
        String orderBy = "COALESCE(NULLIF(a.rating, 0), a.external_score / 2, 0) DESC, a.id DESC";

        assertThat(jdbc.queryForList(
                        "explain select a.id from anime a where a.is_active = TRUE order by " + orderBy + " limit 20",
                        String.class))
                .anyMatch(line -> line.contains("idx_anime_active_rating_order"))
                .noneMatch(line -> line.contains("Sort"));
    }

    private List<AnimeListDto> list(Double minRating, Long cursorId, Double cursorRating) {
        return animeQueryMapper.findAniList(
                null,
                null,
                null,
                null,
                minRating,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "rating",
                20,
                0,
                cursorId,
                cursorRating,
                null);
    }

    private static List<Long> ids(List<AnimeListDto> items) {
        return items.stream().map(AnimeListDto::getAniId).toList();
    }

    private Long anime(String title, Double rating, Double externalScore) {
        return jdbc.queryForObject(
                "insert into anime (title, status, age_rating, rating, external_score, broadcast_day, is_new, is_popular,"
                        + " is_active, is_exclusive, is_completed, is_subtitle, is_dub, is_simulcast)"
                        + " values (?, 'ONGOING', '전체 이용가', ?, ?, '월', true, false, true, false, false, true, false, false)"
                        + " returning id",
                Long.class,
                title,
                rating,
                externalScore);
    }
}
