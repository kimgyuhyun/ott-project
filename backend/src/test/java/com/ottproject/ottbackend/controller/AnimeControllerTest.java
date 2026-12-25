package com.ottproject.ottbackend.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ottproject.ottbackend.dto.AnimeDetailDto;
import com.ottproject.ottbackend.dto.AnimeListDto;
import com.ottproject.ottbackend.service.AnimeCacheService;
import com.ottproject.ottbackend.service.AnimeQueryService;
import com.ottproject.ottbackend.service.FavoriteAnimeService;
import com.ottproject.ottbackend.service.PersonalizedRecommendationService;
import com.ottproject.ottbackend.util.SecurityUtil;
import io.lettuce.core.RedisCommandTimeoutException;
import jakarta.servlet.http.HttpSession;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

/**
 * AnimeController.detail 단위 테스트
 *
 * 여기서 고정하는 규칙(캐시 도입 후 상세 조회 계약)
 * - 공용부는 캐시(getDetailPublic)에서 가져오고, isFavorited 는 요청마다 따로 합성한다.
 * - 찜한 유저와 안 한 유저는 값이 다르고, 비로그인은 false 다(userId=null 을 그대로 넘긴다).
 * - 작품이 없거나 숨겨졌으면(공용부 null) 찜 조회 없이 404 를 돌려준다.
 */
@ExtendWith(MockitoExtension.class)
class AnimeControllerTest {

    @Mock
    private SecurityUtil securityUtil;

    @Mock
    private AnimeCacheService animeCacheService;

    @Mock
    private FavoriteAnimeService favoriteAnimeService;

    @Mock
    private AnimeQueryService animeQueryService;

    @Mock
    private PersonalizedRecommendationService personalizedRecommendationService;

    @Mock
    private HttpSession session;

    @Test
    @DisplayName("Redis 응답 시간 초과 시 실시간 트렌딩은 빈 목록을 반환한다")
    void trendingFallsBackOnRedisTimeout() {
        given(personalizedRecommendationService.getTrendingAnimeIds(10))
                .willThrow(new QueryTimeoutException("timeout", new RedisCommandTimeoutException("timeout")));
        assertThat(controller.getTrending24h(10)).isEmpty();
    }

    @InjectMocks
    private AnimeController controller;

    private static final Long ANI_ID = 1L;

    private MockHttpServletRequest request() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(session);
        return request;
    }

    private AnimeDetailDto publicDto() {
        return AnimeDetailDto.builder().aniId(ANI_ID).title("제목").build();
    }

    @Test
    @DisplayName("찜한 로그인 유저는 isFavorited=true 로 합성된다")
    void favoritedUserGetsTrue() {
        given(securityUtil.getCurrentUserIdOrNull(session)).willReturn(10L);
        given(animeCacheService.getDetailPublic(ANI_ID)).willReturn(publicDto());
        given(favoriteAnimeService.isFavorited(ANI_ID, 10L)).willReturn(true);

        AnimeDetailDto result = controller.detail(ANI_ID, request());

        assertThat(result).isNotNull();
        assertThat(result.getIsFavorited()).isTrue();
    }

    @Test
    @DisplayName("찜하지 않은 로그인 유저는 isFavorited=false")
    void notFavoritedUserGetsFalse() {
        given(securityUtil.getCurrentUserIdOrNull(session)).willReturn(20L);
        given(animeCacheService.getDetailPublic(ANI_ID)).willReturn(publicDto());
        given(favoriteAnimeService.isFavorited(ANI_ID, 20L)).willReturn(false);

        AnimeDetailDto result = controller.detail(ANI_ID, request());

        assertThat(result.getIsFavorited()).isFalse();
    }

    @Test
    @DisplayName("비로그인은 userId=null 을 그대로 넘겨 false 가 된다")
    void anonymousGetsFalse() {
        given(securityUtil.getCurrentUserIdOrNull(session)).willReturn(null);
        given(animeCacheService.getDetailPublic(ANI_ID)).willReturn(publicDto());
        given(favoriteAnimeService.isFavorited(ANI_ID, null)).willReturn(false); // 서비스가 null 을 값싼 false 로 처리

        AnimeDetailDto result = controller.detail(ANI_ID, request());

        assertThat(result.getIsFavorited()).isFalse();
        verify(favoriteAnimeService).isFavorited(eq(ANI_ID), eq((Long) null));
    }

    @Test
    @DisplayName("작품이 없으면 찜 조회 없이 404 를 돌려준다")
    void missingAnimeIsNotFound() {
        given(securityUtil.getCurrentUserIdOrNull(session)).willReturn(10L);
        given(animeCacheService.getDetailPublic(ANI_ID)).willReturn(null);

        assertThatThrownBy(() -> controller.detail(ANI_ID, request()))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode())
                        .isEqualTo(HttpStatus.NOT_FOUND));
        verify(favoriteAnimeService, never()).isFavorited(ANI_ID, 10L);
    }

    @Test
    @DisplayName("로그인한 사용자의 추천과 활동 기록은 세션의 사용자 번호로 처리된다")
    void recommendationsAndActivityUseSessionUser() throws Exception {
        MockHttpSession loginSession = new MockHttpSession();
        given(securityUtil.getCurrentUserIdOrNull(loginSession)).willReturn(10L);
        given(personalizedRecommendationService.getPersonalizedRecommendations(10L, 20))
                .willReturn(List.of(AnimeListDto.builder().aniId(ANI_ID).build()));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(get("/api/anime/recommended").param("size", "20").session(loginSession))
                .andExpect(jsonPath("$[0].aniId").value(ANI_ID));
        mvc.perform(post("/api/anime/activity")
                        .param("animeId", "1")
                        .param("activityType", "view")
                        .session(loginSession))
                .andExpect(status().isOk());

        verify(personalizedRecommendationService).recordUserActivity(10L, ANI_ID, "view");
    }
}
