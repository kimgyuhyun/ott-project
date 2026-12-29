package com.ottproject.ottbackend.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.ottproject.ottbackend.config.SecurityConfig;
import com.ottproject.ottbackend.controller.AnimeController;
import com.ottproject.ottbackend.controller.EmailAuthController;
import com.ottproject.ottbackend.controller.EpisodeCommentsController;
import com.ottproject.ottbackend.controller.FavoriteAnimeController;
import com.ottproject.ottbackend.controller.PlayerSkipController;
import com.ottproject.ottbackend.controller.RatingController;
import com.ottproject.ottbackend.controller.ReviewCommentsController;
import com.ottproject.ottbackend.controller.ReviewsController;
import com.ottproject.ottbackend.controller.SearchController;
import com.ottproject.ottbackend.controller.SocialAuthController;
import com.ottproject.ottbackend.controller.WebSliceTestSupport;
import com.ottproject.ottbackend.dto.AnimeDetailDto;
import com.ottproject.ottbackend.dto.UserResponseDto;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.SkipType;
import com.ottproject.ottbackend.enums.UserRole;
import com.ottproject.ottbackend.handler.OAuth2AuthFailureHandler;
import com.ottproject.ottbackend.handler.OAuth2AuthSuccessHandler;
import com.ottproject.ottbackend.repository.UserRepository;
import com.ottproject.ottbackend.service.AnimeCacheService;
import com.ottproject.ottbackend.service.AnimeQueryService;
import com.ottproject.ottbackend.service.AuthEventService;
import com.ottproject.ottbackend.service.EmailAuthService;
import com.ottproject.ottbackend.service.EpisodeCommentsService;
import com.ottproject.ottbackend.service.FavoriteAnimeService;
import com.ottproject.ottbackend.service.LocalUserDetailsService;
import com.ottproject.ottbackend.service.LoginAttemptService;
import com.ottproject.ottbackend.service.OAuth2UserService;
import com.ottproject.ottbackend.service.PersonalizedRecommendationService;
import com.ottproject.ottbackend.service.PlayerService;
import com.ottproject.ottbackend.service.RatingService;
import com.ottproject.ottbackend.service.RecentSearchService;
import com.ottproject.ottbackend.service.ReviewCommentsService;
import com.ottproject.ottbackend.service.ReviewsService;
import com.ottproject.ottbackend.service.SearchService;
import com.ottproject.ottbackend.service.TurnstileVerifier;
import com.ottproject.ottbackend.service.UserProfileService;
import com.ottproject.ottbackend.service.VerificationEmailService;
import com.ottproject.ottbackend.util.SecurityUtil;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.session.SessionAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.serializer.JdkSerializationRedisSerializer;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.endpoint.OAuth2AccessTokenResponse;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.UriComponentsBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * 로그인 세션의 수명과 끊기 (실제 필터 체인 + 실제 Redis 세션)
 *
 * 지키려는 규칙
 * - 로그인하고 24시간이 지난 세션은 요청이 계속 와도 끝난다. 이메일 로그인과 소셜 로그인이 같다.
 * - 그래서 사용자별 세션 목록(로그인 때만 24시간으로 갱신)이 세션보다 먼저 사라지지 않고,
 *   비밀번호 변경과 "모든 기기에서 로그아웃"이 그 사용자의 세션을 빠짐없이 끊는다.
 * - 로그인하지 않은 요청은 빈 세션을 Redis 에 남기지 않는다.
 * - 비로그인 최근 검색어는 서버가 만든 모양의 번호로만 저장되고 7일 뒤 지워진다.
 * - 회원가입은 그 이메일의 인증코드를 확인한 브라우저(세션)에서만 된다.
 *
 * 세션 만료와 목록은 필터·Spring Session·Redis 의 만료가 맞물려 정해지므로 목으로는 확인되지 않는다.
 * 요청 사이의 상태는 Redis 와 쿠키에만 있어, 앱 인스턴스가 둘일 때와 조건이 같다.
 * 서비스와 소셜 제공자만 목이다.
 */
@WebMvcTest(
        controllers = {
            EmailAuthController.class,
            SocialAuthController.class,
            AnimeController.class,
            FavoriteAnimeController.class,
            ReviewsController.class,
            ReviewCommentsController.class,
            EpisodeCommentsController.class,
            PlayerSkipController.class,
            RatingController.class,
            SearchController.class
        })
@ImportAutoConfiguration({RedisAutoConfiguration.class, SessionAutoConfiguration.class})
@Import({
    SecurityConfig.class,
    SessionAuthenticationFilter.class,
    SecurityUtil.class,
    UserSessionRegistry.class,
    OAuth2AuthSuccessHandler.class,
    RecentSearchService.class,
    WebSliceTestSupport.class
})
@TestPropertySource(
        properties = {
            "spring.security.oauth2.client.registration.google.client-id=test",
            "spring.security.oauth2.client.registration.google.client-secret=test",
            "spring.security.oauth2.client.registration.kakao.client-id=test",
            "spring.security.oauth2.client.registration.kakao.client-secret=test",
            "spring.security.oauth2.client.registration.naver.client-id=test",
            "spring.security.oauth2.client.registration.naver.client-secret=test"
        })
@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers") // testFast 가 제외하는 태그
class SessionRulesTest {

    @Container
    @SuppressWarnings("resource") // 컨테이너 수명은 Testcontainers 가 관리한다
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    @DynamicPropertySource
    static void redis(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> "");
    }

    private static final String EMAIL = "member@example.com";
    private static final Long USER_ID = 20L;
    private static final String SESSION_KEY_PREFIX = "ott:session:sessions:";
    private static final String SESSION_LIST_KEY = "ott:user-sessions:v1:" + USER_ID;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockitoBean
    private EmailAuthService emailAuthService;

    @MockitoBean
    private VerificationEmailService verificationEmailService;

    @MockitoBean
    private AuthEventService authEventService;

    @MockitoBean
    private LoginAttemptService loginAttemptService;

    @MockitoBean
    private TurnstileVerifier turnstileVerifier;

    @MockitoBean
    private UserProfileService userProfileService;

    @MockitoBean
    private LocalUserDetailsService localUserDetailsService;

    @MockitoBean
    private OAuth2UserService oAuth2UserService;

    @MockitoBean
    private OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest> tokenClient;

    @MockitoBean
    private OAuth2AuthFailureHandler oAuth2AuthFailureHandler;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private RedisTemplate<String, Object> objectRedisTemplate;

    @MockitoBean
    private AnimeQueryService animeQueryService;

    @MockitoBean
    private PersonalizedRecommendationService personalizedRecommendationService;

    @MockitoBean
    private AnimeCacheService animeCacheService;

    @MockitoBean
    private FavoriteAnimeService favoriteAnimeService;

    @MockitoBean
    private ReviewsService reviewsService;

    @MockitoBean
    private ReviewCommentsService reviewCommentsService;

    @MockitoBean
    private EpisodeCommentsService episodeCommentsService;

    @MockitoBean
    private PlayerService playerService;

    @MockitoBean
    private RatingService ratingService;

    @MockitoBean
    private SearchService searchService;

    @BeforeEach
    void setUp() {
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            connection.serverCommands().flushAll();
            return null;
        });
        User member = User.createLocalUser(EMAIL, "encoded", "회원");
        ReflectionTestUtils.setField(member, "id", USER_ID);
        given(userRepository.findByEmail(EMAIL)).willReturn(Optional.of(member));
        given(loginAttemptService.tryAcquireAttempt(anyString())).willReturn(true);
        given(emailAuthService.login(anyString(), anyString()))
                .willReturn(UserResponseDto.builder()
                        .id(USER_ID)
                        .email(EMAIL)
                        .role(UserRole.USER)
                        .build());
    }

    // ===== 로그인 후 24시간 =====

    @Test
    @DisplayName("이메일로 로그인한 지 24시간이 지난 세션은 계속 쓰이고 있었어도 끝난다")
    void emailLoginEndsAfter24Hours() throws Exception {
        Cookie session = loginByEmail();
        assertThat(isLoggedIn(session)).isTrue();

        letTimePass(session, Duration.ofHours(23));
        assertThat(isLoggedIn(session)).as("23시간 뒤").isTrue();

        letTimePass(session, Duration.ofHours(1));
        assertThat(isLoggedIn(session)).as("24시간 뒤").isFalse();
        assertThat(sessionKeys()).as("Redis 에 남은 세션").isEmpty();
    }

    @Test
    @DisplayName("소셜로 로그인한 지 24시간이 지난 세션도 끝난다")
    void socialLoginEndsAfter24Hours() throws Exception {
        Cookie session = loginBySocial();
        assertThat(isLoggedIn(session)).isTrue();

        letTimePass(session, Duration.ofHours(23));
        assertThat(isLoggedIn(session)).as("23시간 뒤").isTrue();

        letTimePass(session, Duration.ofHours(1));
        assertThat(isLoggedIn(session)).as("24시간 뒤").isFalse();
    }

    @Test
    @DisplayName("24시간은 세션이 만들어진 때가 아니라 로그인한 때부터 센다")
    void countsFromLoginNotFromSessionCreation() throws Exception {
        Cookie session = loginByEmail();
        shiftBack(session, "creationTime", Duration.ofHours(30)); // 로그인 전부터 쓰던 세션에 로그인한 경우

        assertThat(isLoggedIn(session)).isTrue();
    }

    @Test
    @DisplayName("로그인 시각이 없는 세션(배포 때 이미 있던 세션)은 만들어진 지 24시간이 지나면 끝난다")
    void sessionWithoutLoginTimeUsesCreationTime() throws Exception {
        Cookie session = loginByEmail();
        redisTemplate.opsForHash().delete(sessionKey(session), "sessionAttr:loginAt");
        assertThat(isLoggedIn(session)).as("만든 지 24시간이 안 된 세션").isTrue();

        shiftBack(session, "creationTime", Duration.ofHours(24));

        assertThat(isLoggedIn(session)).as("만든 지 24시간이 지난 세션").isFalse();
    }

    // ===== 다른 기기 끊기 =====

    @Test
    @DisplayName("모든 기기에서 로그아웃하면 이메일·소셜로 로그인한 기기와 지금 기기의 세션이 모두 끝난다")
    void logoutAllEndsEverySession() throws Exception {
        Cookie phone = loginByEmail();
        Cookie tablet = loginBySocial();
        Cookie current = loginByEmail();

        assertThat(status(post("/api/auth/logout-all").cookie(current))).isEqualTo(200);

        assertThat(isLoggedIn(phone)).as("이메일로 로그인한 다른 기기").isFalse();
        assertThat(isLoggedIn(tablet)).as("소셜로 로그인한 다른 기기").isFalse();
        assertThat(isLoggedIn(current)).as("지금 기기").isFalse();
    }

    @Test
    @DisplayName("하루 넘게 쓰이던 세션이 있어도 모든 기기에서 로그아웃 뒤에는 남지 않는다")
    void logoutAllLeavesNoLongLivedSession() throws Exception {
        Cookie old = loginByEmail();
        letTimePass(old, Duration.ofHours(25));
        Cookie current = loginByEmail();

        assertThat(status(post("/api/auth/logout-all").cookie(current))).isEqualTo(200);

        assertThat(isLoggedIn(old)).isFalse();
        assertThat(isLoggedIn(current)).isFalse();
    }

    @Test
    @DisplayName("로그인하지 않았으면 모든 기기에서 로그아웃은 401 이다")
    void logoutAllRequiresLogin() throws Exception {
        assertThat(status(post("/api/auth/logout-all"))).isEqualTo(401);
    }

    @Test
    @DisplayName("비밀번호를 바꾸면 하루 넘게 쓰이던 세션까지 끊기고 지금 기기는 로그인된 채 남는다")
    void passwordChangeEndsOtherSessionsOnly() throws Exception {
        Cookie old = loginByEmail();
        letTimePass(old, Duration.ofHours(25));
        Cookie phone = loginBySocial();
        Cookie current = loginByEmail();

        int changed = status(put("/api/auth/settings/change-password")
                .cookie(current)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"currentPassword\":\"old-password\",\"newPassword\":\"new-password\"}"));

        assertThat(changed).isEqualTo(200);
        assertThat(isLoggedIn(old)).as("하루 넘게 쓰이던 세션").isFalse();
        assertThat(isLoggedIn(phone)).as("다른 기기").isFalse();
        assertThat(isLoggedIn(current)).as("지금 기기").isTrue();
    }

    // ===== 이메일 인증을 마친 브라우저 =====

    @Test
    @DisplayName("이메일을 인증한 브라우저는 그 이메일로 한 번 가입할 수 있다")
    void verifiedBrowserRegistersOnce() throws Exception {
        Cookie browser = verifyEmail("New@example.com", null);

        assertThat(status(register("new@example.com").cookie(browser)))
                .as("대소문자만 다른 같은 이메일")
                .isEqualTo(200);
        assertThat(status(register("new@example.com").cookie(browser)))
                .as("같은 인증으로 다시 가입")
                .isEqualTo(400);
    }

    @Test
    @DisplayName("다른 브라우저에서 인증한 이메일로는 가입할 수 없다")
    void otherBrowserCannotUseVerification() throws Exception {
        verifyEmail("new@example.com", null);
        Cookie other = verifyEmail("other@example.com", null);

        assertThat(status(register("new@example.com"))).as("세션 없는 요청").isEqualTo(400);
        assertThat(status(register("new@example.com").cookie(other)))
                .as("다른 이메일을 인증한 브라우저")
                .isEqualTo(400);
        verify(emailAuthService, never()).register(any());
    }

    @Test
    @DisplayName("인증을 마치면 세션 번호가 바뀌어 그 전의 번호로는 가입할 수 없다")
    void sessionIdChangesOnVerification() throws Exception {
        Cookie before = verifyEmail("first@example.com", null);
        Cookie after = verifyEmail("new@example.com", before);

        assertThat(status(register("new@example.com").cookie(before))).isEqualTo(400);
        assertThat(status(register("new@example.com").cookie(after))).isEqualTo(200);
    }

    @Test
    @DisplayName("로그인한 채 이메일을 인증해 세션 번호가 바뀌어도 모든 기기에서 로그아웃하면 끊긴다")
    void sessionRenewedByVerificationIsStillRevocable() throws Exception {
        Cookie phone = verifyEmail("new@example.com", loginByEmail());
        assertThat(isLoggedIn(phone)).isTrue();
        Cookie current = loginByEmail();

        assertThat(status(post("/api/auth/logout-all").cookie(current))).isEqualTo(200);

        assertThat(isLoggedIn(phone)).isFalse();
    }

    // ===== 빈 세션 =====

    /** 로그인하지 않아도 보안 규칙을 통과하고, 로그인했으면 사용자를 확인하는 주소 */
    private static final List<String> OPTIONAL_LOGIN_ENDPOINTS = List.of(
            "GET /api/anime/1",
            "GET /api/anime/1/detail",
            "GET /api/anime/1/reviews",
            "GET /api/reviews/1/comments",
            "GET /api/reviews/1/comments/2/replies",
            "GET /api/episodes/1/comments",
            "GET /api/episodes/1/comments/2/replies",
            "POST /api/episodes/1/skips/track",
            "GET /api/anime/1/ratings/me",
            "DELETE /api/auth/withdraw",
            "PUT /api/auth/settings/change-password",
            "POST /api/auth/logout",
            "GET /api/search/recent",
            "GET /api/oauth2/user-info");

    static List<String> optionalLoginEndpoints() {
        return OPTIONAL_LOGIN_ENDPOINTS;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("optionalLoginEndpoints")
    @DisplayName("로그인하지 않은 요청은 세션을 만들지 않는다")
    void anonymousRequestLeavesNoSession(String endpoint) throws Exception {
        MockHttpServletResponse response =
                mvc.perform(call(endpoint)).andReturn().getResponse();

        assertThat(response.getStatus()).isLessThan(500);
        assertThat(sessionKeys()).as("%s 뒤 Redis 에 남은 세션", endpoint).isEmpty();
    }

    @Test
    @DisplayName("실패한 로그인은 세션을 만들지 않는다")
    void failedLoginLeavesNoSession() throws Exception {
        given(emailAuthService.login(anyString(), anyString()))
                .willThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "비밀번호 불일치"));
        assertThat(status(loginRequest())).as("비밀번호가 틀림").isEqualTo(401);

        given(loginAttemptService.tryAcquireAttempt(anyString())).willReturn(false);
        assertThat(status(loginRequest())).as("이번 시도로 상한을 넘김").isEqualTo(429);

        given(loginAttemptService.isBlocked(anyString())).willReturn(true);
        assertThat(status(loginRequest())).as("이미 잠김").isEqualTo(429);

        assertThat(sessionKeys()).isEmpty();
    }

    @Test
    @DisplayName("로그인한 사람의 조회와 기록에는 그 사용자가 넘어간다")
    void loggedInRequestCarriesUser() throws Exception {
        Cookie session = loginByEmail();
        given(animeCacheService.getDetailPublic(1L)).willReturn(new AnimeDetailDto());

        for (String endpoint : OPTIONAL_LOGIN_ENDPOINTS.subList(0, 9)) {
            assertThat(status(call(endpoint).cookie(session))).as(endpoint).isLessThan(500);
        }

        verify(favoriteAnimeService).isFavorited(1L, USER_ID);
        verify(animeQueryService).detail(1L, USER_ID);
        verify(reviewsService).list(1L, USER_ID, "latest", 0, 10);
        verify(reviewCommentsService).listByReview(1L, USER_ID, 0, 10, "latest");
        verify(reviewCommentsService).listReplies(2L, USER_ID);
        verify(episodeCommentsService).listByEpisode(1L, USER_ID, 0, 10, "latest");
        verify(episodeCommentsService).listReplies(2L, USER_ID);
        verify(playerService).trackUsage(USER_ID, 1L, SkipType.INTRO, 3);
        verify(ratingService).getUserRating(USER_ID, 1L);
    }

    // ===== 비로그인 최근 검색어 =====

    @Test
    @DisplayName("서버가 만든 모양의 번호는 그대로 쓰고, 검색어는 7일 뒤 지워진다")
    void keepsWellFormedAnonIdForSevenDays() throws Exception {
        Cookie anonId = new Cookie("anonId", "AbCdEf0123456789_-xyZQ");

        MockHttpServletResponse added =
                mvc.perform(addRecentSearch().cookie(anonId)).andReturn().getResponse();

        assertThat(added.getStatus()).isEqualTo(200);
        assertThat(added.getCookie("anonId")).as("새로 발급한 번호").isNull();
        String key = "ott:recent-search:v1:anon:" + anonId.getValue();
        assertRetention(key, Duration.ofDays(7));

        redisTemplate.expire(key, Duration.ofMinutes(1));
        assertThat(status(get("/api/search/recent").cookie(anonId))).isEqualTo(200);
        assertRetention(key, Duration.ofDays(7));

        redisTemplate.expire(key, Duration.ofMinutes(1));
        assertThat(status(delete("/api/search/recent").param("term", "없는 검색어").cookie(anonId)))
                .isEqualTo(200);
        assertRetention(key, Duration.ofDays(7));
    }

    @Test
    @DisplayName("로그인한 사람의 최근 검색어는 30일 동안 남는다")
    void keepsMemberSearchesForThirtyDays() throws Exception {
        assertThat(status(addRecentSearch().cookie(loginByEmail()))).isEqualTo(200);

        assertRetention("ott:recent-search:v1:user:" + USER_ID, Duration.ofDays(30));
    }

    @ParameterizedTest(name = "[{index}]")
    @NullSource
    @ValueSource(
            strings = {
                "a",
                "AbCdEf0123456789_-xyZ",
                "AbCdEf0123456789_-xyZQQ",
                "AbCdEf0123456789:*xyZQ",
                "AbCdEf0123456789_-xyZQAbCdEf0123456789_-xyZQAbCdEf0123456789_-xyZQ"
            })
    @DisplayName("번호가 없거나 모양이 다르면 새 번호를 발급해 그 번호로 저장한다")
    void replacesMalformedAnonId(String value) throws Exception {
        MockHttpServletRequestBuilder request = addRecentSearch();
        if (value != null) {
            request.cookie(new Cookie("anonId", value));
        }

        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(response.getCookie("anonId")).as("새로 발급한 번호").isNotNull();
        String issued = response.getCookie("anonId").getValue();
        assertThat(redisTemplate.keys("ott:recent-search:v1:*")).containsExactly("ott:recent-search:v1:anon:" + issued);

        MockHttpServletResponse next = mvc.perform(get("/api/search/recent").cookie(new Cookie("anonId", issued)))
                .andReturn()
                .getResponse();
        assertThat(next.getCookie("anonId")).as("발급한 번호를 다시 보냈을 때").isNull();
        assertThat(next.getContentAsString(StandardCharsets.UTF_8)).contains("검색어");
    }

    @ParameterizedTest(name = "[{index}] HTTPS={0}")
    @ValueSource(booleans = {true, false})
    @DisplayName("HTTPS 요청에 발급하는 번호 쿠키만 HTTPS 전용으로 표시한다")
    void marksAnonIdCookieSecureOnHttps(boolean https) throws Exception {
        MockHttpServletResponse response =
                mvc.perform(addRecentSearch().secure(https)).andReturn().getResponse();

        assertThat(response.getCookie("anonId")).as("새로 발급한 번호").isNotNull();
        assertThat(response.getCookie("anonId").getSecure()).isEqualTo(https);
    }

    // ===== 도우미 =====

    private static MockHttpServletRequestBuilder call(String endpoint) {
        String[] parts = endpoint.split(" ");
        return request(HttpMethod.valueOf(parts[0]), parts[1])
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"type\":\"INTRO\",\"atSec\":3,"
                        + "\"currentPassword\":\"old-password\",\"newPassword\":\"new-password\"}");
    }

    private static MockHttpServletRequestBuilder loginRequest() {
        return post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + EMAIL + "\",\"password\":\"password\"}");
    }

    private static MockHttpServletRequestBuilder addRecentSearch() {
        return post("/api/search/recent")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"term\":\"검색어\"}");
    }

    private void assertRetention(String key, Duration expected) {
        assertThat(redisTemplate.getExpire(key))
                .as("%s 의 남은 시간(초)", key)
                .isBetween(expected.toSeconds() - 60, expected.toSeconds());
    }

    private Cookie verifyEmail(String email, Cookie session) throws Exception {
        given(verificationEmailService.verifyCode(email, "123456")).willReturn(true);
        MockHttpServletRequestBuilder request =
                post("/api/auth/verify-code").param("email", email).param("code", "123456");
        if (session != null) {
            request.cookie(session);
        }
        MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return sessionCookie(response);
    }

    private static MockHttpServletRequestBuilder register(String email) {
        return post("/api/auth/register")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"password\",\"name\":\"회원\"}");
    }

    private Cookie loginByEmail() throws Exception {
        MockHttpServletResponse response =
                mvc.perform(loginRequest()).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return sessionCookie(response);
    }

    /** 인가 요청 → 콜백까지 실제 소셜 로그인 경로를 지난다. 토큰 교환과 회원 정보 조회만 목이다. */
    private Cookie loginBySocial() throws Exception {
        given(tokenClient.getTokenResponse(any()))
                .willReturn(OAuth2AccessTokenResponse.withToken("token")
                        .tokenType(OAuth2AccessToken.TokenType.BEARER)
                        .expiresIn(60)
                        .build());
        given(oAuth2UserService.loadUser(any()))
                .willReturn(new DefaultOAuth2User(
                        List.of(new SimpleGrantedAuthority("ROLE_USER")), Map.of("userEmail", EMAIL), "userEmail"));

        MockHttpServletResponse authorization = mvc.perform(get("/login/oauth2/authorization/kakao"))
                .andReturn()
                .getResponse();
        // 주소에 적힌 state 는 인코딩돼 있다. 콜백에는 풀어서 보낸다.
        String state = UriComponentsBuilder.fromUriString(authorization.getRedirectedUrl())
                .build()
                .getQueryParams()
                .getFirst("state");
        MockHttpServletResponse callback = mvc.perform(get("/login/oauth2/code/kakao")
                        .cookie(sessionCookie(authorization))
                        .param("code", "code")
                        .param("state", java.net.URLDecoder.decode(state, StandardCharsets.UTF_8)))
                .andReturn()
                .getResponse();
        assertThat(callback.getRedirectedUrl()).contains("/oauth2/success");
        return sessionCookie(callback);
    }

    private static Cookie sessionCookie(MockHttpServletResponse response) {
        Cookie cookie = response.getCookie("JSESSIONID");
        assertThat(cookie).as("세션 쿠키").isNotNull();
        return new Cookie(cookie.getName(), cookie.getValue());
    }

    private int status(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }

    /** 보안 필터가 붙인 인증 정보로 답하는 주소다. 비로그인이면 401 이다. */
    private boolean isLoggedIn(Cookie session) throws Exception {
        int status = status(get("/api/oauth2/user-info").cookie(session));
        assertThat(status).isIn(200, 401);
        return status == 200;
    }

    private static String sessionKey(Cookie session) {
        return SESSION_KEY_PREFIX + new String(Base64.getDecoder().decode(session.getValue()), StandardCharsets.UTF_8);
    }

    private List<String> sessionKeys() {
        return List.copyOf(redisTemplate.keys(SESSION_KEY_PREFIX + "*"));
    }

    /**
     * 그 시간 동안 세션이 계속 쓰인 상황을 만든다. 세션에 적힌 시각을 과거로 밀고,
     * 로그인 때만 갱신되는 사용자별 세션 목록은 그만큼 만료를 줄인다.
     */
    private void letTimePass(Cookie session, Duration elapsed) {
        shiftBack(session, "creationTime", elapsed);
        shiftBack(session, "sessionAttr:loginAt", elapsed);
        Long remaining = redisTemplate.getExpire(SESSION_LIST_KEY);
        if (remaining > elapsed.toSeconds()) {
            redisTemplate.expire(SESSION_LIST_KEY, Duration.ofSeconds(remaining - elapsed.toSeconds()));
        } else {
            redisTemplate.delete(SESSION_LIST_KEY);
        }
    }

    /** 세션 해시의 시각(에포크 밀리초) 필드를 과거로 민다. 필드가 없으면 그대로 둔다. */
    private void shiftBack(Cookie session, String field, Duration elapsed) {
        JdkSerializationRedisSerializer serializer = new JdkSerializationRedisSerializer();
        byte[] key = sessionKey(session).getBytes(StandardCharsets.UTF_8);
        byte[] hashField = field.getBytes(StandardCharsets.UTF_8);
        redisTemplate.execute((RedisCallback<Void>) connection -> {
            Object value = serializer.deserialize(connection.hashCommands().hGet(key, hashField));
            if (value != null) {
                long shifted = Instant.ofEpochMilli((Long) value).minus(elapsed).toEpochMilli();
                connection.hashCommands().hSet(key, hashField, serializer.serialize(shifted));
            }
            return null;
        });
    }
}
