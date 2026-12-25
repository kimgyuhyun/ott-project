package com.ottproject.ottbackend.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.ottproject.ottbackend.dto.EpisodeDto;
import com.ottproject.ottbackend.dto.FavoriteAnimeDto;
import com.ottproject.ottbackend.mybatis.AnimeQueryMapper;
import com.ottproject.ottbackend.mybatis.EpisodeMapper;
import com.ottproject.ottbackend.mybatis.FavoriteQueryMapper;
import com.ottproject.ottbackend.mybatis.PlayerQueryMapper;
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
 * 숨긴 작품·회차가 사용자 조회에서 빠지는지 확인한다 (실제 PostgreSQL)
 *
 * - 노출 여부는 매퍼 XML 의 WHERE 조건에만 있어서 목으로는 확인되지 않는다.
 * - 숨기기는 되돌릴 수 있는 동작이다. 찜 기록은 지우지 않으므로 다시 공개하면 목록에 돌아와야 한다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 컨테이너 URL 을 쓰기 위해 자동 대체를 끈다
@Import(MyBatisSliceTestSupport.class)
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그. 컨테이너를 띄우는 값이 비싸서 편집 직후 되먹임용 실행에서는 뺀다.
@TestPropertySource(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 한 트랜잭션이면 MyBatis 가 같은 조회의 앞 결과를 돌려줘 바뀐 노출 여부를 못 본다
class HiddenContentQueryTest {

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
    private AnimeQueryMapper animeQueryMapper;

    @Autowired
    private EpisodeMapper episodeMapper;

    @Autowired
    private FavoriteQueryMapper favoriteQueryMapper;

    @Autowired
    private PlayerQueryMapper playerQueryMapper;

    @Autowired
    private JdbcTemplate jdbc;

    private Long animeId;
    private Long userId;

    /** 마이그레이션이 넣는 데모 작품(1~5화)을 쓴다. */
    @BeforeEach
    void setUp() {
        animeId = jdbc.queryForObject(
                "select anime_id from episodes group by anime_id having count(*) >= 5 order by anime_id limit 1",
                Long.class);
        jdbc.update("update anime set is_active = true where id = ?", animeId);
        jdbc.update("update episodes set is_active = true, is_released = true where anime_id = ?", animeId);
        jdbc.update("delete from ani_favorites");
        jdbc.update("delete from episode_progress");
        jdbc.update("delete from users where email = 'viewer@example.com'");
        userId = jdbc.queryForObject(
                "insert into users (email, password, name, role, auth_provider, email_verified, enabled, created_at, updated_at)"
                        + " values ('viewer@example.com', 'encoded', '시청자', 'USER', 'LOCAL', true, true, now(), now())"
                        + " returning id",
                Long.class);
        jdbc.update("insert into ani_favorites (user_id, ani_id, created_at) values (?, ?, now())", userId, animeId);
    }

    @Test
    @DisplayName("숨긴 작품은 상세에 나오지 않는다")
    void hiddenAnimeHasNoDetail() {
        assertThat(animeQueryMapper.findAniDetailByAniId(animeId)).isNotNull();
        assertThat(animeQueryMapper.findAniDetailByAniIdWithUser(animeId, userId))
                .isNotNull();

        hideAnime();

        assertThat(animeQueryMapper.findAniDetailByAniId(animeId)).isNull();
        assertThat(animeQueryMapper.findAniDetailByAniIdWithUser(animeId, userId))
                .isNull();
    }

    @Test
    @DisplayName("상세의 회차 목록에는 볼 수 있는 회차만 나온다")
    void episodeListHasOnlyVisibleEpisodes() {
        updateEpisode(2, "is_active = false");
        updateEpisode(3, "is_released = false");

        assertThat(animeQueryMapper.findEpisodesByAniId(animeId))
                .extracting(EpisodeDto::getEpisodeNumber)
                .contains(1, 4, 5)
                .doesNotContain(2, 3);
    }

    @Test
    @DisplayName("다음 회차는 숨긴 회차와 비공개 회차를 건너뛴다")
    void nextEpisodeSkipsHiddenOnes() {
        updateEpisode(2, "is_active = false");
        updateEpisode(3, "is_released = false");

        assertThat(episodeMapper.findNextEpisode(animeId, 1).getEpisodeNumber()).isEqualTo(4);

        hideAnime();

        assertThat(episodeMapper.findNextEpisode(animeId, 1)).isNull();
    }

    @Test
    @DisplayName("숨긴 작품은 찜 목록과 개수에서 빠지고 다시 공개하면 돌아온다")
    void favoriteListFollowsVisibility() {
        hideAnime();
        assertThat(favoriteQueryMapper.findFavoriteAnimesByUser(userId, null, 20, 0))
                .isEmpty();
        assertThat(favoriteQueryMapper.countFavoriteAnimesByUser(userId)).isZero();

        jdbc.update("update anime set is_active = true where id = ?", animeId);
        List<FavoriteAnimeDto> restored = favoriteQueryMapper.findFavoriteAnimesByUser(userId, null, 20, 0);
        assertThat(restored).extracting(FavoriteAnimeDto::getAniId).containsExactly(animeId);
        assertThat(favoriteQueryMapper.countFavoriteAnimesByUser(userId)).isEqualTo(1);
    }

    @Test
    @DisplayName("숨긴 작품은 최근본 목록에서도 빠진다")
    void recentListFollowsVisibility() {
        jdbc.update(
                "insert into episode_progress (user_id, episode_id, position_sec, duration_sec, updated_at, hidden_in_recent)"
                        + " select ?, id, 100, 1400, now(), false from episodes where anime_id = ? and episode_number = 1",
                userId,
                animeId);
        assertThat(playerQueryMapper.findRecentAnimeByUser(userId, 20, 0, null, null))
                .hasSize(1);

        hideAnime();

        assertThat(playerQueryMapper.findRecentAnimeByUser(userId, 20, 0, null, null))
                .isEmpty();
    }

    private void hideAnime() {
        jdbc.update("update anime set is_active = false where id = ?", animeId);
    }

    private void updateEpisode(int number, String assignment) {
        jdbc.update(
                "update episodes set " + assignment + " where anime_id = ? and episode_number = ?", animeId, number);
    }
}
