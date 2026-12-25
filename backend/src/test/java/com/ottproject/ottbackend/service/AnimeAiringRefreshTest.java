package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.ottproject.ottbackend.config.QuerydslConfig;
import com.ottproject.ottbackend.dto.admin.AnimeBulkCurationRequest;
import com.ottproject.ottbackend.dto.admin.AnimeCurationSearchCondition;
import com.ottproject.ottbackend.dto.admin.AnimeCurationUpdateRequest;
import com.ottproject.ottbackend.dto.jikan.AnimeDetailsJikanDto;
import com.ottproject.ottbackend.entity.Anime;
import com.ottproject.ottbackend.enums.AnimeStatus;
import com.ottproject.ottbackend.repository.AnimeRepository;
import com.ottproject.ottbackend.repository.MyBatisSliceTestSupport;
import com.ottproject.ottbackend.repository.curation.AnimeCurationQueryRepository;
import java.time.LocalDate;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 이미 수집한 작품을 다시 수집할 때의 방영 정보 갱신 (실제 PostgreSQL)
 *
 * - 수집과 운영자 수정이 같은 열을 쓰므로, 둘을 실제로 커밋해 가며 마지막에 남는 값을 확인한다.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE) // 컨테이너 URL 을 쓰기 위해 자동 대체를 끈다
@Import({
    MyBatisSliceTestSupport.class,
    QuerydslConfig.class,
    AnimeCurationQueryRepository.class,
    AnimeCurationService.class,
    SimpleJikanDataMapper.class,
    SimpleAnimeDataCollectorService.class
})
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그
@TestPropertySource(properties = {"spring.flyway.enabled=true", "spring.jpa.hibernate.ddl-auto=validate"})
@Transactional(propagation = Propagation.NOT_SUPPORTED) // 수집과 수정이 각자 커밋돼야 한다
class AnimeAiringRefreshTest {

    private static final Long MAL_ID = 990001L;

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
    private SimpleJikanApiService jikanApiService;

    @MockitoBean
    private AnimeBatchProcessor animeBatchProcessor;

    @MockitoBean
    private AnimeCacheService animeCacheService;

    @Autowired
    private SimpleAnimeDataCollectorService collector;

    @Autowired
    private AnimeCurationService curationService;

    @Autowired
    private AnimeRepository animeRepository;

    @Autowired
    private JdbcTemplate jdbc;

    private Long animeId;

    @BeforeEach
    void collectAiringAnime() {
        jdbc.update("delete from anime where mal_id = ?", MAL_ID);
        jikanReturns("Currently Airing", null, null);
        assertThat(collector.collectAnime(MAL_ID)).isTrue();
        animeId = jdbc.queryForObject("select id from anime where mal_id = ?", Long.class, MAL_ID);
        assertThat(saved().getStatus()).isEqualTo(AnimeStatus.ONGOING);
    }

    @Test
    @DisplayName("방영이 끝난 작품을 다시 수집하면 완결로 바뀌고 종료일과 화수가 채워진다")
    void finishedAnimeBecomesCompleted() {
        jikanReturns("Finished Airing", "2026-03-28T00:00:00+00:00", 12);

        assertThat(collector.collectAnime(MAL_ID)).isTrue();

        Anime anime = saved();
        assertThat(anime.getStatus()).isEqualTo(AnimeStatus.COMPLETED);
        assertThat(anime.getIsCompleted()).isTrue();
        assertThat(anime.getEndDate()).isEqualTo(LocalDate.of(2026, 3, 28));
        assertThat(anime.getTotalEpisodes()).isEqualTo(12);
        verify(animeCacheService).evictDetail(animeId);
    }

    @Test
    @DisplayName("운영자가 제목을 고친 작품도 방영 상태는 갱신되고, 고친 제목은 남는다")
    void renamedAnimeIsStillRefreshed() {
        AnimeCurationUpdateRequest request = updateRequest();
        request.setTitle("운영자가 고친 제목");
        curationService.update(animeId, request);
        jikanReturns("Finished Airing", null, 12);

        assertThat(collector.collectAnime(MAL_ID)).isTrue();

        assertThat(saved().getStatus()).isEqualTo(AnimeStatus.COMPLETED);
        assertThat(saved().getTitle()).isEqualTo("운영자가 고친 제목");
    }

    @Test
    @DisplayName("운영자가 완결 여부를 고친 작품은 다시 수집해도 그대로 둔다")
    void keepsCompletionEditedByOperator() {
        AnimeCurationUpdateRequest request = updateRequest();
        request.setIsCompleted(true);
        curationService.update(animeId, request);

        assertThat(collector.collectAnime(MAL_ID)).isFalse();

        assertThat(saved().getIsCompleted()).isTrue();
        verify(animeBatchProcessor).processAnimeAssociationsWithData(anyLong(), any()); // 처음 수집한 한 번뿐이다
    }

    @Test
    @DisplayName("일괄 수정으로 고친 완결 여부도 그대로 두고, 값이 그대로였던 작품은 계속 갱신한다")
    void keepsCompletionEditedInBulk() {
        bulkSetCompleted(false); // 이미 false 라 바뀌는 것이 없다
        jikanReturns("Finished Airing", null, 12);
        assertThat(collector.collectAnime(MAL_ID)).isTrue();
        assertThat(saved().getIsCompleted()).isTrue();

        bulkSetCompleted(false);
        assertThat(collector.collectAnime(MAL_ID)).isFalse();
        assertThat(saved().getIsCompleted()).isFalse();
    }

    @Test
    @DisplayName("수집한 점수는 외부 점수 칸에만 들어가고, 다시 수집해도 회원 별점은 그대로다")
    void collectsScoreIntoExternalScoreOnly() {
        assertThat(saved().getRating()).isNull();
        assertThat(saved().getRatingCount()).isZero();
        assertThat(saved().getExternalScore()).isEqualTo(8.7);
        jdbc.update("update anime set rating = 5.0, rating_count = 1, external_score = null where id = ?", animeId);

        collector.collectAnime(MAL_ID);

        assertThat(saved().getExternalScore()).isEqualTo(8.7);
        assertThat(saved().getRating()).isEqualTo(5.0);
        assertThat(saved().getRatingCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("응답에 방영 상태가 없으면 저장된 상태를 바꾸지 않는다")
    void ignoresResponseWithoutStatus() {
        jikanReturns(null, null, null);

        assertThat(collector.collectAnime(MAL_ID)).isFalse();

        assertThat(saved().getStatus()).isEqualTo(AnimeStatus.ONGOING);
        verify(animeCacheService, never()).evictDetail(animeId);
    }

    private void bulkSetCompleted(boolean completed) {
        AnimeCurationSearchCondition condition = new AnimeCurationSearchCondition();
        condition.setTitleKeyword("재수집 확인용 작품");
        AnimeBulkCurationRequest bulk = new AnimeBulkCurationRequest();
        bulk.setCondition(condition);
        bulk.setIsCompleted(completed);
        bulk.setExpectedCount(1);
        curationService.applyBulkCuration(bulk);
    }

    private AnimeCurationUpdateRequest updateRequest() {
        AnimeCurationUpdateRequest request = new AnimeCurationUpdateRequest();
        request.setVersion(saved().getVersion());
        return request;
    }

    private Anime saved() {
        return animeRepository.findByIdWithoutLock(animeId).orElseThrow();
    }

    private void jikanReturns(String status, String airedTo, Integer episodes) {
        AnimeDetailsJikanDto.Data details = new AnimeDetailsJikanDto.Data();
        details.setMal_id(MAL_ID);
        details.setTitle("재수집 확인용 작품");
        details.setRating("PG-13 - Teens 13 or older");
        details.setScore(8.7);
        details.setScored_by(120000);
        details.setStatus(status);
        details.setEpisodes(episodes);
        AnimeDetailsJikanDto.Aired aired = new AnimeDetailsJikanDto.Aired();
        aired.setFrom("2026-01-05T00:00:00+00:00");
        aired.setTo(airedTo);
        details.setAired(aired);
        given(jikanApiService.getAnimeDetails(MAL_ID)).willReturn(details);
    }
}
