package com.ottproject.ottbackend.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.ottproject.ottbackend.dto.AnimeListDto;
import com.ottproject.ottbackend.dto.PagedResponse;
import com.ottproject.ottbackend.mybatis.MypageStatsQueryMapper;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 작품 찾기 화면의 필터가 서버에서 걸러지는지 확인한다 (실제 PostgreSQL)
 *
 * - 목록과 개수는 매퍼 XML 의 같은 조건을 써야 한다. 둘이 다르면 화면이 다음 쪽을 잘못 판단한다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 컨테이너 URL 을 쓰기 위해 자동 대체를 끈다
@Import({MyBatisSliceTestSupport.class, AnimeQueryService.class})
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그. 컨테이너를 띄우는 값이 비싸서 편집 직후 되먹임용 실행에서는 뺀다.
@TestPropertySource(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 픽스처를 JdbcTemplate 으로 커밋하고 조회한다
class AnimeListFilterQueryTest {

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
    private MypageStatsQueryMapper mypageStatsQueryMapper;

    @Autowired
    private JdbcTemplate jdbc;

    private List<Long> animeIds;

    @BeforeEach
    void setUp() {
        // 네 작품만 남기고 숨겨, 연도별로 하나씩 둔다
        animeIds = jdbc.queryForList("select id from anime order by id limit 4", Long.class);
        jdbc.update("update anime set is_active = false");
        int[] years = {1999, 2000, 2009, 2010};
        for (int i = 0; i < years.length; i++) {
            jdbc.update(
                    "update anime set is_active = true, is_exclusive = ?, year = ? where id = ?",
                    i % 2 == 0,
                    years[i],
                    animeIds.get(i));
        }
    }

    @Test
    @DisplayName("연도 범위는 양 끝을 포함하고, 한쪽만 줘도 된다")
    void filtersByYearRange() {
        assertFound(list(2000, 2009, null), animeIds.get(1), animeIds.get(2));
        assertFound(list(null, 1999, null), animeIds.get(0));
        assertFound(list(2010, null, null), animeIds.get(3));
        assertFound(list(null, null, null), animeIds.toArray(Long[]::new));
    }

    @Test
    @DisplayName("멤버십 전용 조건은 연도 범위와 함께 걸린다")
    void filtersByExclusive() {
        assertFound(list(null, null, true), animeIds.get(0), animeIds.get(2));
        assertFound(list(2000, 2009, true), animeIds.get(2));
    }

    @Test
    @DisplayName("요일별 신작에는 방영이 끝난 작품이 나오지 않는다")
    void weeklyExcludesFinishedAnime() {
        jdbc.update("update anime set is_new = true, broadcast_day = '월', status = 'ONGOING', is_completed = false");
        jdbc.update("update anime set status = 'COMPLETED', is_completed = true where id = ?", animeIds.get(0));
        jdbc.update("update anime set is_completed = true where id = ?", animeIds.get(1)); // 운영자가 완결만 켠 작품
        jdbc.update("update anime set status = 'COMPLETED' where id = ?", animeIds.get(2)); // 상태만 고친 작품

        assertThat(animeQueryService.getWeeklyByDay("월", 20))
                .extracting(AnimeListDto::getAniId)
                .containsExactly(animeIds.get(3));
    }

    @Test
    @DisplayName("활동 통계의 댓글 수는 리뷰 댓글과 회차 댓글을 모두 센다")
    void countsBothCommentKinds() {
        Long userId = jdbc.queryForObject(
                "insert into users (email, password, name) values ('stats@example.com', 'encoded', '통계') returning id",
                Long.class);
        Long reviewId = jdbc.queryForObject(
                "insert into reviews (user_id, ani_id, content, status) values (?, ?, '리뷰', 'ACTIVE') returning id",
                Long.class,
                userId,
                animeIds.get(0));
        Long episodeId = jdbc.queryForObject("select min(id) from episodes", Long.class);
        jdbc.update(
                "insert into comments (user_id, review_id, content, status) values (?, ?, '댓글', 'ACTIVE')",
                userId,
                reviewId);
        jdbc.update(
                "insert into episode_comments (user_id, episode_id, content, status)"
                        + " values (?, ?, '댓글', 'ACTIVE'), (?, ?, '지운 댓글', 'DELETED')",
                userId,
                episodeId,
                userId,
                episodeId);

        assertThat(mypageStatsQueryMapper.findMypageStatsByUserId(userId).getCommentCount())
                .isEqualTo(2);
    }

    private PagedResponse<AnimeListDto> list(Integer yearFrom, Integer yearTo, Boolean isExclusive) {
        return animeQueryService.list(
                null,
                null,
                null,
                null,
                yearFrom,
                yearTo,
                null,
                null,
                null,
                null,
                isExclusive,
                null,
                null,
                null,
                "id",
                0,
                20,
                null);
    }

    private void assertFound(PagedResponse<AnimeListDto> page, Long... expected) {
        assertThat(page.getItems()).extracting(AnimeListDto::getAniId).containsExactlyInAnyOrder(expected);
        assertThat(page.getTotal()).isEqualTo(expected.length);
    }
}
