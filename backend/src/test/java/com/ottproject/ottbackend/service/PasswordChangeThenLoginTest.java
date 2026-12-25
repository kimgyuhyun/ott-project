package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.ottproject.ottbackend.dto.AuthRegisterRequestDto;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.repository.SocialAccountRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

/**
 * 비밀번호를 바꾼 뒤 저장된 값이 새 비밀번호와 맞는지 본다.
 *
 * EmailAuthServiceTest 는 UserService 를 목으로 두어, UserService.saveUser 가 비밀번호를 한 번 더 암호화하는 것을
 * 볼 수 없다. 여기서는 두 서비스와 BCrypt 를 실물로 두고 저장소만 목으로 둔다.
 */
class PasswordChangeThenLoginTest {

    private static final String EMAIL = "user@example.com";
    private static final String OLD_PASSWORD = "old-password";
    private static final String NEW_PASSWORD = "new-password";

    private final UserRepository userRepository = mock(UserRepository.class);
    private final PasswordEncoder encoder = new BCryptPasswordEncoder(4); // 강도는 결과와 무관하다. 빠르게 돌린다
    private final VerificationEmailService verificationEmailService = mock(VerificationEmailService.class);
    private EmailAuthService emailAuthService;
    private User user;

    @BeforeEach
    void setUp() {
        user = User.createLocalUser(EMAIL, encoder.encode(OLD_PASSWORD), "사용자");
        given(userRepository.findByEmail(EMAIL)).willReturn(Optional.of(user));
        given(userRepository.save(any(User.class))).willAnswer(invocation -> invocation.getArgument(0));
        emailAuthService = new EmailAuthService(
                new UserService(userRepository, encoder),
                encoder,
                mock(AuthenticationManager.class),
                verificationEmailService,
                mock(MembershipCommandService.class),
                mock(SocialAccountRepository.class));
    }

    @Test
    @DisplayName("비밀번호를 바꾸면 저장된 값이 새 비밀번호와 맞는다(새 비밀번호로 로그인된다)")
    void newPasswordMatchesAfterChange() {
        emailAuthService.changePassword(EMAIL, OLD_PASSWORD, NEW_PASSWORD);

        assertThat(encoder.matches(NEW_PASSWORD, user.getPassword()))
                .as("저장된 비밀번호가 새 비밀번호와 맞는가")
                .isTrue();
    }

    @Test
    @DisplayName("비밀번호를 바꾸면 옛 비밀번호는 맞지 않는다")
    void oldPasswordNoLongerMatches() {
        emailAuthService.changePassword(EMAIL, OLD_PASSWORD, NEW_PASSWORD);

        assertThat(encoder.matches(OLD_PASSWORD, user.getPassword())).isFalse();
    }

    // 한글은 글자당 3바이트라 25자면 75바이트다. BCrypt 는 72바이트까지만 받는다
    private static final String OVER_72_BYTES = "가".repeat(25);

    @Test
    @DisplayName("새 비밀번호가 72바이트를 넘으면 400 으로 거절하고 옛 비밀번호를 그대로 둔다")
    void rejectsNewPasswordOverBcryptLimit() {
        assertThatThrownBy(() -> emailAuthService.changePassword(EMAIL, OLD_PASSWORD, OVER_72_BYTES))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(400));

        assertThat(encoder.matches(OLD_PASSWORD, user.getPassword())).isTrue();
    }

    @Test
    @DisplayName("72바이트인 새 비밀번호는 받는다")
    void acceptsNewPasswordAtBcryptLimit() {
        String atLimit = "가".repeat(24);

        emailAuthService.changePassword(EMAIL, OLD_PASSWORD, atLimit);

        assertThat(encoder.matches(atLimit, user.getPassword())).isTrue();
    }

    @Test
    @DisplayName("가입도 비밀번호가 72바이트를 넘으면 400 으로 거절한다")
    void rejectsRegisterPasswordOverBcryptLimit() {
        AuthRegisterRequestDto request = new AuthRegisterRequestDto();
        request.setEmail("new@example.com");
        request.setPassword(OVER_72_BYTES);
        request.setName("새사용자");
        given(verificationEmailService.isEmailVerified("new@example.com")).willReturn(true);

        assertThatThrownBy(() -> emailAuthService.register(request))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(400));

        verify(userRepository, never()).save(any(User.class));
    }
}
