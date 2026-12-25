package com.ottproject.ottbackend.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.exception.GlobalExceptionHandler;
import com.ottproject.ottbackend.repository.SocialAccountRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import com.ottproject.ottbackend.security.UserSessionRegistry;
import com.ottproject.ottbackend.service.AuthEventService;
import com.ottproject.ottbackend.service.EmailAuthService;
import com.ottproject.ottbackend.service.LoginAttemptService;
import com.ottproject.ottbackend.service.MembershipCommandService;
import com.ottproject.ottbackend.service.TurnstileVerifier;
import com.ottproject.ottbackend.service.UserService;
import com.ottproject.ottbackend.service.VerificationEmailService;
import com.ottproject.ottbackend.util.SecurityUtil;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * 비밀번호 변경 요청 → 응답 경계 테스트
 *
 * 지키려는 규칙
 * - 현재 비밀번호가 틀리거나 새 비밀번호가 규칙에 안 맞으면 이유가 담긴 400 이다. 화면이 message 를 그대로 보여 준다.
 * - 거절된 요청의 비밀번호는 로그에 남지 않는다.
 * - 현재 비밀번호 확인도 로그인과 같은 시도 상한을 받는다. 상한을 넘기면 비교하지 않는다.
 *
 * 환경: 컨트롤러와 서비스, BCrypt 는 실물이고 저장소와 Redis 를 쓰는 협력 객체만 목이다.
 */
@ExtendWith(OutputCaptureExtension.class)
class PasswordChangeBoundaryTest {

    private static final String EMAIL = "user@example.com";
    private static final String OLD_PASSWORD = "old-password";

    private final UserRepository userRepository = mock(UserRepository.class);
    private final LoginAttemptService loginAttemptService = mock(LoginAttemptService.class);
    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4); // 강도는 결과와 무관하다. 빠르게 돌린다
    private User user;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        user = User.createLocalUser(EMAIL, encoder.encode(OLD_PASSWORD), "사용자");
        given(userRepository.findByEmail(EMAIL)).willReturn(Optional.of(user));
        given(userRepository.save(any(User.class))).willAnswer(invocation -> invocation.getArgument(0));
        given(loginAttemptService.tryAcquireAttempt(EMAIL)).willReturn(true);
        EmailAuthService emailAuthService = new EmailAuthService(
                new UserService(userRepository, encoder),
                encoder,
                mock(AuthenticationManager.class),
                mock(VerificationEmailService.class),
                mock(MembershipCommandService.class),
                mock(SocialAccountRepository.class));
        mvc = MockMvcBuilders.standaloneSetup(new EmailAuthController(
                        emailAuthService,
                        mock(VerificationEmailService.class),
                        mock(AuthEventService.class),
                        loginAttemptService,
                        mock(TurnstileVerifier.class),
                        mock(UserSessionRegistry.class),
                        mock(SecurityUtil.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    private ResultActions change(String currentPassword, String newPassword) throws Exception {
        return mvc.perform(put("/api/auth/settings/change-password")
                .sessionAttr("userEmail", EMAIL)
                .contentType(MediaType.APPLICATION_JSON)
                .content(new ObjectMapper()
                        .writeValueAsString(Map.of("currentPassword", currentPassword, "newPassword", newPassword))));
    }

    @Test
    @DisplayName("규칙에 맞으면 새 비밀번호로 바뀌고 시도 횟수를 초기화한다")
    void changesPassword() throws Exception {
        change(OLD_PASSWORD, "new-pw").andExpect(status().isOk());

        assertThat(encoder.matches("new-pw", user.getPassword())).isTrue();
        verify(loginAttemptService).reset(EMAIL);
    }

    @Test
    @DisplayName("현재 비밀번호가 틀리면 이유가 담긴 400 이고, 센 시도를 되돌리지 않는다")
    void wrongCurrentPasswordIs400WithReason() throws Exception {
        change("wrong-password", "new-password")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("현재 비밀번호가 올바르지 않습니다."));

        assertThat(encoder.matches(OLD_PASSWORD, user.getPassword())).isTrue();
        verify(loginAttemptService).tryAcquireAttempt(EMAIL);
        verify(loginAttemptService, never()).reset(anyString());
    }

    @Test
    @DisplayName("새 비밀번호가 6자보다 짧으면 이유가 담긴 400 이고, 비밀번호가 로그에 남지 않는다")
    void shortNewPasswordIs400AndNotLogged(CapturedOutput output) throws Exception {
        change(OLD_PASSWORD, "q7Zx9")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("새 비밀번호는 최소 6자 이상이어야 합니다."));

        assertThat(encoder.matches(OLD_PASSWORD, user.getPassword())).isTrue();
        assertThat(output.getAll())
                .contains("새 비밀번호는 최소 6자 이상이어야 합니다.") // 거절 로그가 실제로 잡히는지
                .doesNotContain("q7Zx9")
                .doesNotContain(OLD_PASSWORD);
    }

    @Test
    @DisplayName("시도 상한을 넘기면 현재 비밀번호가 맞아도 429 이고 바꾸지 않는다")
    void attemptOverLimitIs429() throws Exception {
        given(loginAttemptService.tryAcquireAttempt(EMAIL)).willReturn(false);

        change(OLD_PASSWORD, "new-password").andExpect(status().isTooManyRequests());

        assertThat(encoder.matches(OLD_PASSWORD, user.getPassword())).isTrue();
    }
}
