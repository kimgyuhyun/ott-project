package com.ottproject.ottbackend.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ottproject.ottbackend.config.SecurityConfig;
import com.ottproject.ottbackend.handler.OAuth2AuthFailureHandler;
import com.ottproject.ottbackend.handler.OAuth2AuthSuccessHandler;
import com.ottproject.ottbackend.repository.UserRepository;
import com.ottproject.ottbackend.security.SessionAuthenticationFilter;
import com.ottproject.ottbackend.service.EpisodeCommentsService;
import com.ottproject.ottbackend.service.LocalUserDetailsService;
import com.ottproject.ottbackend.service.OAuth2UserService;
import com.ottproject.ottbackend.service.ReviewCommentsService;
import com.ottproject.ottbackend.service.ReviewsService;
import com.ottproject.ottbackend.util.SecurityUtil;
import jakarta.servlet.http.HttpSession;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * 리뷰·댓글의 쓰기 주소와, 로그인 없이 열린 쓰기 주소 전체의 인가 규칙 테스트
 *
 * 지키려는 규칙
 * - 리뷰·댓글을 한꺼번에 지우는 요청은 로그인하지 않은 사람에게도 일반 회원에게도 열리지 않는다
 * - 남의 댓글 상태는 일반 회원이 바꿀 수 없다
 * - 답글 조회는 댓글 조회처럼 로그인 없이 된다
 * - 로그인 없이 통과하는 쓰기 주소는 정해진 목록뿐이다(새로 늘면 실패한다)
 *
 * 진짜 SecurityConfig 와 세션 필터, 진짜 SecurityUtil 을 올리고 서비스만 목으로 둔다.
 * 엔드포인트가 아예 없어도(404·405) 막힌 것으로 본다.
 */
@WebMvcTest(controllers = {ReviewsController.class, ReviewCommentsController.class, EpisodeCommentsController.class})
@Import({SecurityConfig.class, SessionAuthenticationFilter.class, SecurityUtil.class, WebSliceTestSupport.class})
@TestPropertySource(
        properties = {
            "spring.security.oauth2.client.registration.google.client-id=test",
            "spring.security.oauth2.client.registration.google.client-secret=test",
            "spring.security.oauth2.client.registration.kakao.client-id=test",
            "spring.security.oauth2.client.registration.kakao.client-secret=test",
            "spring.security.oauth2.client.registration.naver.client-id=test",
            "spring.security.oauth2.client.registration.naver.client-secret=test"
        })
class CommunityWriteAuthorizationTest {

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private ReviewsService reviewsService;

    @MockitoBean
    private ReviewCommentsService reviewCommentsService;

    @MockitoBean
    private EpisodeCommentsService episodeCommentsService;

    @MockitoBean
    private LocalUserDetailsService localUserDetailsService;

    @MockitoBean
    private OAuth2UserService oAuth2UserService;

    @MockitoBean
    private OAuth2AuthSuccessHandler oAuth2AuthSuccessHandler;

    @MockitoBean
    private OAuth2AuthFailureHandler oAuth2AuthFailureHandler;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private ClientRegistrationRepository clientRegistrationRepository;

    /** 로그인 처리가 세션에 넣는 값과 같은 모양의 일반 회원 세션 */
    private static MockHttpSession memberSession() {
        MockHttpSession session = new MockHttpSession();
        session.setAttribute("userEmail", "member@example.com");
        session.setAttribute("userId", 20L);
        session.setAttribute("userRole", "USER");
        return session;
    }

    @ParameterizedTest(name = "비로그인 DELETE {0}")
    @ValueSource(strings = {"/api/anime/1/reviews", "/api/reviews/1/comments", "/api/episodes/1/comments"})
    @DisplayName("로그인하지 않은 사람은 리뷰·댓글을 한꺼번에 지울 수 없다")
    void anonymousCannotBulkDelete(String path) throws Exception {
        int status = mvc.perform(delete(path)).andReturn().getResponse().getStatus();

        assertThat(status).as("비로그인 DELETE %s 의 응답 상태", path).isBetween(400, 499);
        verifyNoInteractions(reviewsService, reviewCommentsService, episodeCommentsService);
    }

    @ParameterizedTest(name = "일반 회원 DELETE {0}")
    @ValueSource(strings = {"/api/anime/1/reviews", "/api/reviews/1/comments", "/api/episodes/1/comments"})
    @DisplayName("일반 회원도 리뷰·댓글을 한꺼번에 지울 수 없다")
    void memberCannotBulkDelete(String path) throws Exception {
        int status = mvc.perform(delete(path).session(memberSession()))
                .andReturn()
                .getResponse()
                .getStatus();

        assertThat(status).as("일반 회원 DELETE %s 의 응답 상태", path).isBetween(400, 499);
        verifyNoInteractions(reviewsService, reviewCommentsService, episodeCommentsService);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
            strings = {
                "/api/reviews/1/comments/2/status?status=DELETED",
                "/api/reviews/1/comments/2/status?status=ACTIVE",
                "/api/episodes/1/comments/2/status?status=DELETED",
                "/api/episodes/1/comments/2/status?status=ACTIVE"
            })
    @DisplayName("일반 회원은 댓글 상태를 직접 바꿀 수 없다(남의 댓글 지우기, 신고로 숨은 댓글 되살리기)")
    void memberCannotChangeCommentStatus(String path) throws Exception {
        int status = mvc.perform(patch(path).session(memberSession()))
                .andReturn()
                .getResponse()
                .getStatus();

        assertThat(status).as("일반 회원 PATCH %s 의 응답 상태", path).isBetween(400, 499);
        verifyNoInteractions(reviewCommentsService, episodeCommentsService);
    }

    @ParameterizedTest(name = "비로그인 GET {0}")
    @ValueSource(strings = {"/api/reviews/1/comments/2/replies", "/api/episodes/1/comments/2/replies"})
    @DisplayName("답글 조회는 댓글 조회처럼 로그인 없이 된다")
    void anonymousCanReadReplies(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().isOk());
    }

    /**
     * 컨트롤러 전부의 쓰기 매핑을 모아 비로그인으로 보내고, 보안 규칙이 막지 않는 것을 모은다.
     * 보안 규칙이 막으면 진입점이 쓰는 문구가 본문에 있다. 슬라이스에 없는 컨트롤러의 주소는 통과하면 404 가 난다.
     */
    @Test
    @DisplayName("로그인 없이 보안 규칙을 통과하는 쓰기 주소는 정해진 목록뿐이다")
    void publicWriteEndpointsAreExactlyTheKnownList() throws Exception {
        Set<String> open = new TreeSet<>();
        for (String endpoint : writeEndpoints()) {
            if (!blockedBySecurity(endpoint)) open.add(endpoint);
        }

        assertThat(open)
                .containsExactlyInAnyOrder(
                        // 로그인 전에 쓰는 것
                        "POST /api/auth/register",
                        "POST /api/auth/login",
                        "POST /api/auth/logout",
                        "POST /api/auth/send-verification-code",
                        "POST /api/auth/verify-code",
                        "POST /api/oauth2/logout",
                        // 결제사가 부르는 것
                        "POST /api/payments/webhook",
                        // 비로그인도 쓰는 기록
                        "POST /api/episodes/{id}/skips/track",
                        "POST /api/anime/activity",
                        "POST /api/search/recent",
                        "DELETE /api/search/recent",
                        // 규칙은 열려 있고 컨트롤러가 세션을 확인하는 것
                        "DELETE /api/auth/withdraw",
                        "PUT /api/auth/settings/change-password",
                        "PUT /api/oauth2/nickname");
    }

    /** HttpSession 을 파라미터로 받으면 스프링이 세션을 새로 만든다. 비로그인도 들어오는 주소면 요청마다 빈 세션이 쌓인다. */
    @Test
    @DisplayName("HttpSession 을 파라미터로 받는 주소는 로그인해야 들어온다")
    void endpointsTakingSessionRequireLogin() throws Exception {
        Set<String> open = new TreeSet<>();
        for (String endpoint : endpoints(Set.of(RequestMethod.values()), method -> List.of(method.getParameterTypes())
                .contains(HttpSession.class))) {
            if (!blockedBySecurity(endpoint)) open.add(endpoint);
        }

        // 로그아웃은 세션을 저장하기 전에 무효로 만들어 남기지 않는다
        assertThat(open).containsExactly("POST /api/auth/logout");
    }

    private boolean blockedBySecurity(String endpoint) throws Exception {
        String[] parts = endpoint.split(" ");
        String path = parts[1].replaceAll("\\{[^}]+}", "1");
        var response = mvc.perform(request(HttpMethod.valueOf(parts[0]), path))
                .andReturn()
                .getResponse();
        return response.getStatus() == 401 && response.getContentAsString().contains("Authentication required");
    }

    private static List<String> writeEndpoints() throws ClassNotFoundException {
        return endpoints(
                Set.of(RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE),
                method -> true);
    }

    private static List<String> endpoints(Set<RequestMethod> httpMethods, Predicate<Method> filter)
            throws ClassNotFoundException {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String> endpoints = new ArrayList<>();
        for (var bean : scanner.findCandidateComponents("com.ottproject.ottbackend")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping.class);
            String[] basePaths = base == null || base.path().length == 0 ? new String[] {""} : base.path();
            for (Method method : type.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class);
                if (mapping == null || !filter.test(method)) continue;
                String[] paths = mapping.path().length == 0 ? new String[] {""} : mapping.path();
                for (RequestMethod httpMethod : mapping.method()) {
                    if (!httpMethods.contains(httpMethod)) continue;
                    for (String b : basePaths) for (String p : paths) endpoints.add(httpMethod + " " + b + p);
                }
            }
        }
        return endpoints;
    }
}
