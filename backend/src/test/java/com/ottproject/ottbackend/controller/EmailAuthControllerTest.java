package com.ottproject.ottbackend.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.ottproject.ottbackend.dto.AuthLoginRequestDto;
import com.ottproject.ottbackend.dto.ChangePasswordRequestDto;
import com.ottproject.ottbackend.security.UserSessionRegistry;
import com.ottproject.ottbackend.service.AuthEventService;
import com.ottproject.ottbackend.service.EmailAuthService;
import com.ottproject.ottbackend.service.LoginAttemptService;
import com.ottproject.ottbackend.service.TurnstileVerifier;
import com.ottproject.ottbackend.service.VerificationEmailService;
import com.ottproject.ottbackend.util.SecurityUtil;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.validation.BeanPropertyBindingResult;
import org.springframework.web.server.ResponseStatusException;

/**
 * EmailAuthController 단위 테스트(비밀번호 변경, 로그인 시도 제한, 인증코드 발송 주소 검증)
 *
 * 여기서 고정하는 규칙(PLATFORM 4절)
 * - 비밀번호 변경이 성공하면 그 사용자의 다른 세션을 끊는다. 탈취된 세션이 살아 있으면 변경은 아무것도 막지 못한다.
 * - 현재 비밀번호가 틀려 변경이 실패하면 세션을 건드리지 않는다.
 * - 로그인 시도는 사람 확인을 통과한 뒤에 센다. 사람 확인 실패까지 세면 봇이 토큰 없이 요청만 보내 남의 계정을 잠근다.
 * - 시도 상한을 넘긴 로그인은 비밀번호를 비교하지 않는다. 동시 요청에서 상한이 지켜지는지는 LoginAttemptLimitTest 가 본다.
 */
@ExtendWith(MockitoExtension.class)
class EmailAuthControllerTest {

    private static final Long USER_ID = 7L;
    private static final String EMAIL = "user@example.com";

    @Mock
    private EmailAuthService emailAuthService;

    @Mock
    private VerificationEmailService verificationEmailService;

    @Mock
    private AuthEventService authEventService;

    @Mock
    private LoginAttemptService loginAttemptService;

    @Mock
    private TurnstileVerifier turnstileVerifier;

    @Mock
    private UserSessionRegistry userSessionRegistry;

    @Mock
    private SecurityUtil securityUtil;

    private EmailAuthController controller;
    private MockHttpSession session;
    private ChangePasswordRequestDto request;

    @BeforeEach
    void setUp() {
        controller = new EmailAuthController(
                emailAuthService,
                verificationEmailService,
                authEventService,
                loginAttemptService,
                turnstileVerifier,
                userSessionRegistry,
                securityUtil);
        session = new MockHttpSession();
        session.setAttribute("userEmail", EMAIL);
        request = new ChangePasswordRequestDto();
        request.setCurrentPassword("old-password");
        request.setNewPassword("new-password");
    }

    private MockHttpServletRequest servletRequest() {
        MockHttpServletRequest servletRequest = new MockHttpServletRequest();
        servletRequest.setSession(session);
        return servletRequest;
    }

    @Test
    @DisplayName("비밀번호 변경이 성공하면 현재 세션을 뺀 다른 세션을 끊는다")
    void revokesOtherSessionsAfterPasswordChange() {
        given(loginAttemptService.tryAcquireAttempt(EMAIL)).willReturn(true);
        given(securityUtil.getCurrentUserIdOrNull(session)).willReturn(USER_ID);

        controller.changePassword(servletRequest(), request, new BeanPropertyBindingResult(request, "request"));

        verify(emailAuthService).changePassword(EMAIL, "old-password", "new-password");
        verify(userSessionRegistry).revokeOthersKeepingCurrent(USER_ID, session.getId());
    }

    @Test
    @DisplayName("현재 비밀번호가 틀려 변경이 실패하면 세션을 건드리지 않는다")
    void keepsSessionsWhenPasswordChangeFails() {
        given(loginAttemptService.tryAcquireAttempt(EMAIL)).willReturn(true);
        willThrow(new RuntimeException("현재 비밀번호가 올바르지 않습니다."))
                .given(emailAuthService)
                .changePassword(anyString(), anyString(), anyString());

        assertThatThrownBy(() -> controller.changePassword(
                        servletRequest(), request, new BeanPropertyBindingResult(request, "request")))
                .isInstanceOf(RuntimeException.class);

        verify(userSessionRegistry, never()).revokeOthersKeepingCurrent(any(), any());
    }

    // ===== 인증코드 발송 주소 검증 =====

    private static String emailOfLength(int length) {
        String domain = "@example.com";
        return "a".repeat(length - domain.length()) + domain;
    }

    private void assertRejectedAsMalformed(String email) {
        assertThatThrownBy(() -> controller.sendVerificationCode(email, "token"))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(400));
        verify(turnstileVerifier, never()).verify(any());
        verify(verificationEmailService, never()).sendVerificationEmail(anyString());
    }

    @Test
    @DisplayName("254자 주소로는 인증코드를 보낸다")
    void sendsCodeToLongestAllowedEmail() {
        given(turnstileVerifier.verify("token")).willReturn(true);

        controller.sendVerificationCode(emailOfLength(254), "token");

        verify(verificationEmailService).sendVerificationEmail(emailOfLength(254));
    }

    @Test
    @DisplayName("255자 주소는 400 으로 거부한다")
    void rejectsTooLongEmail() {
        assertRejectedAsMalformed(emailOfLength(255));
    }

    @Test
    @DisplayName("형식 검사를 느리게 만드는 긴 입력도 바로 거부한다")
    void rejectsSlowPatternInputImmediately() {
        String slowInput = "!@" + "!.".repeat(50_000) + "@";

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertRejectedAsMalformed(slowInput));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a@b..com", "a@.b.com", "a@b.com."})
    @DisplayName("도메인의 점 위치가 잘못된 주소는 메일 발송까지 가지 않고 400 으로 거부한다")
    void rejectsMisplacedDotsInDomain(String email) {
        assertRejectedAsMalformed(email);
    }

    // ===== 로그인 시도 제한 =====

    private void login() {
        AuthLoginRequestDto login = new AuthLoginRequestDto();
        login.setEmail(EMAIL);
        login.setPassword("wrong-password");
        controller.login(login, servletRequest(), new MockHttpServletResponse());
    }

    @Test
    @DisplayName("사람 확인에 실패한 로그인은 시도로 세지 않는다 - 봇이 토큰 없이 요청만 보내 남의 계정을 잠그지 못한다")
    void failedTurnstileIsNotCountedAsAttempt() {
        given(loginAttemptService.isChallengeRequired(EMAIL)).willReturn(true);
        given(turnstileVerifier.verify(any())).willReturn(false);

        assertThatThrownBy(this::login).isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(
                        e.getStatusCode().value())
                .isEqualTo(401));

        verify(loginAttemptService, never()).tryAcquireAttempt(anyString());
        verify(emailAuthService, never()).login(anyString(), anyString());
    }

    @Test
    @DisplayName("시도 상한을 넘기면 비밀번호를 비교하지 않고 429 로 거부한다")
    void attemptOverLimitSkipsPasswordCheck() {
        given(loginAttemptService.tryAcquireAttempt(EMAIL)).willReturn(false);

        assertThatThrownBy(this::login).isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(
                        e.getStatusCode().value())
                .isEqualTo(429));

        verify(emailAuthService, never()).login(anyString(), anyString());
    }

    @Test
    @DisplayName("Redis 로그인 제한 조회가 실패하면 비밀번호 비교와 세션 생성을 하지 않는다")
    void redisFailureStopsLoginBeforeCreatingSession() {
        AuthLoginRequestDto login = new AuthLoginRequestDto();
        login.setEmail(EMAIL);
        login.setPassword("wrong-password");
        MockHttpServletRequest request = new MockHttpServletRequest();
        given(loginAttemptService.isBlocked(EMAIL))
                .willThrow(new org.springframework.data.redis.RedisConnectionFailureException("offline"));
        assertThatThrownBy(() -> controller.login(login, request, new MockHttpServletResponse()))
                .isInstanceOf(org.springframework.data.redis.RedisConnectionFailureException.class);
        assertThat(request.getSession(false)).isNull();
        verify(emailAuthService, never()).login(anyString(), anyString());
    }
}
