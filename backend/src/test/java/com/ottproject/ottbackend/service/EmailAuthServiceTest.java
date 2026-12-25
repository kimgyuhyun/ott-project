package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.ottproject.ottbackend.dto.AuthRegisterRequestDto;
import com.ottproject.ottbackend.dto.UserResponseDto;
import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.enums.AuthProvider;
import com.ottproject.ottbackend.enums.UserRole;
import com.ottproject.ottbackend.repository.SocialAccountRepository;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.server.ResponseStatusException;

/**
 * EmailAuthService 단위 테스트
 *
 * 지키려는 규칙(이메일 인증 흐름)
 * - 가입은 이메일 중복을 막는다(계정 탈취/혼선 방지)
 * - 로그인 실패 사유는 계정 존재 여부를 노출하지 않는다(계정 열거 공격 방어)
 * - 비활성(탈퇴) 계정은 401 이 아니라 403 으로 구분한다
 * - 비밀번호 변경은 현재 비밀번호를 반드시 확인한다(세션 탈취 시 계정 영구 탈취 방지)
 * - 탈퇴는 구독을 즉시 해지한 뒤(잔여기간 환불 없이 소멸) 익명화와 소셜 연동 해제를 함께 한다
 *   (둘 중 하나만 되면 로그인 수단만 끊긴 채 이메일이 점유된 계정이 남는다)
 *
 * 경계 메모
 * - 비밀번호 암호화는 UserService.saveUser 안에서 일어난다. 여기서는 userService 가 목이라
 *   "평문을 그대로 넘긴다"까지만 검증한다(암호화 자체는 UserService 의 책임).
 * - login 은 인증을 AuthenticationManager 에 위임하므로, 소셜 가입자 차단·비번 대조 같은
 *   판단은 LocalUserDetailsService/DaoAuthenticationProvider 몫이다. 이 테스트는 위임 결과
 *   (예외 종류)를 어떤 HTTP 상태로 번역하는지만 본다.
 */
@ExtendWith(MockitoExtension.class)
class EmailAuthServiceTest {

    @Mock
    private UserService userService;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private AuthenticationManager authenticationManager;

    @Mock
    private VerificationEmailService verificationEmailService;

    @Mock
    private MembershipCommandService membershipCommandService;

    @Mock
    private SocialAccountRepository socialAccountRepository;

    @InjectMocks
    private EmailAuthService service;

    private User localUser() {
        User user = User.createLocalUser("user@test.com", "encoded-pw", "홍길동");
        user.setId(1L);
        return user;
    }

    private AuthRegisterRequestDto registerReq() {
        AuthRegisterRequestDto req = new AuthRegisterRequestDto();
        req.setEmail("user@test.com");
        req.setPassword("raw-pw");
        req.setName("홍길동");
        return req;
    }

    // ===== 회원가입 =====

    @Test
    @DisplayName("가입 - 이미 가입된 이메일이면 409, 저장을 시도조차 하지 않는다")
    void registerWithDuplicateEmailIsRejected() {
        given(userService.existsByEmail("user@test.com")).willReturn(true);

        assertThatThrownBy(() -> service.register(registerReq()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("이미 가입된 이메일입니다");
        verify(userService, never()).saveUser(any());
    }

    @Test
    @DisplayName("가입 - 이메일 인증 티켓이 없으면 400, 계정을 만들지 않는다(소유 증명 없는 가입 차단)")
    void registerWithoutEmailVerificationIsRejected() {
        given(userService.existsByEmail("user@test.com")).willReturn(false);
        given(verificationEmailService.isEmailVerified("user@test.com")).willReturn(false);

        // 프론트 3단계를 건너뛰고 /api/auth/register 를 직접 호출한 경우.
        // 막지 않으면 남의 이메일로 가입되고, Turnstile 봇 방어도 함께 우회된다.
        assertThatThrownBy(() -> service.register(registerReq()))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("이메일 인증이 필요합니다");
        verify(userService, never()).saveUser(any());
        // 실패한 가입이 티켓을 소비하면 안 된다
        verify(verificationEmailService, never()).consumeVerification(any());
    }

    @Test
    @DisplayName("가입 - 인증된 이메일이면 LOCAL/USER 권한 + emailVerified=true 로 저장한다")
    void registerCreatesVerifiedLocalUser() {
        given(userService.existsByEmail("user@test.com")).willReturn(false);
        given(verificationEmailService.isEmailVerified("user@test.com")).willReturn(true);
        given(userService.saveUser(any(User.class))).willAnswer(inv -> inv.getArgument(0));

        service.register(registerReq());

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userService).saveUser(captor.capture());
        User saved = captor.getValue();
        assertThat(saved.getEmail()).isEqualTo("user@test.com");
        assertThat(saved.getName()).isEqualTo("홍길동");
        // 이메일 가입자는 소셜 경로로 오인되면 비번 검증이 통째로 우회된다(LocalUserDetailsService 참고)
        assertThat(saved.getAuthProvider()).isEqualTo(AuthProvider.LOCAL);
        // 가입 요청으로 관리자가 만들어지면 안 된다
        assertThat(saved.getRole()).isEqualTo(UserRole.USER);
        // 암호화는 UserService.saveUser 의 책임 → 여기서는 평문이 그대로 넘어가는 게 정상
        assertThat(saved.getPassword()).isEqualTo("raw-pw");
        // createLocalUser 는 false 로 고정하므로, 인증을 거쳤다는 사실을 계정에 남겨야 한다
        assertThat(saved.isEmailVerified()).isTrue();
    }

    @Test
    @DisplayName("가입 - 저장에 성공하면 인증 티켓을 소비한다(인증 1회로 계정 여러 개 방지)")
    void registerConsumesVerificationTicket() {
        given(userService.existsByEmail("user@test.com")).willReturn(false);
        given(verificationEmailService.isEmailVerified("user@test.com")).willReturn(true);
        given(userService.saveUser(any(User.class))).willAnswer(inv -> inv.getArgument(0));

        service.register(registerReq());

        verify(verificationEmailService).consumeVerification("user@test.com");
    }

    @Test
    @DisplayName("가입 - 저장이 실패하면 티켓을 소비하지 않는다(재시도 시 인증을 다시 받게 하면 안 된다)")
    void registerKeepsTicketWhenSaveFails() {
        given(userService.existsByEmail("user@test.com")).willReturn(false);
        given(verificationEmailService.isEmailVerified("user@test.com")).willReturn(true);
        given(userService.saveUser(any(User.class))).willThrow(new RuntimeException("db down"));

        assertThatThrownBy(() -> service.register(registerReq())).isInstanceOf(RuntimeException.class);
        verify(verificationEmailService, never()).consumeVerification(any());
    }

    // ===== 로그인 =====

    @Test
    @DisplayName("로그인 - 비활성(탈퇴) 계정은 403")
    void loginWithDisabledAccountIsForbidden() {
        given(authenticationManager.authenticate(any())).willThrow(new DisabledException("disabled"));

        assertThatThrownBy(() -> service.login("user@test.com", "raw-pw"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("비활성화된 계정입니다")
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("로그인 - 비밀번호 불일치는 401이고, 계정 존재 여부를 노출하지 않는다")
    void loginWithWrongPasswordIsUnauthorized() {
        given(authenticationManager.authenticate(any())).willThrow(new BadCredentialsException("bad"));

        assertThatThrownBy(() -> service.login("user@test.com", "wrong-pw"))
                .isInstanceOf(ResponseStatusException.class)
                // "비밀번호가 틀렸다"가 아니라 둘 중 무엇이 틀렸는지 알 수 없는 문구여야 한다
                .hasMessageContaining("이메일 또는 비밀번호가 올바르지 않습니다")
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        // 인증에서 막혔으므로 사용자 조회까지 가지 않는다(응답 DTO 를 만들 일도 없다)
        verify(userService, never()).findByEmail(any());
    }

    @Test
    @DisplayName("로그인 - 없는 이메일도 비밀번호 불일치와 같은 401 메시지를 쓴다(계정 열거 방어)")
    void loginWithUnknownEmailGivesSameMessageAsWrongPassword() {
        given(authenticationManager.authenticate(any())).willThrow(new BadCredentialsException("no user"));

        assertThatThrownBy(() -> service.login("nobody@test.com", "raw-pw"))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("이메일 또는 비밀번호가 올바르지 않습니다");
    }

    @Test
    @DisplayName("로그인 성공 - 인증 통과 후 사용자 정보를 DTO 로 반환한다")
    void loginSucceeds() {
        User user = localUser();
        given(userService.findByEmail("user@test.com")).willReturn(Optional.of(user));

        UserResponseDto dto = service.login("user@test.com", "raw-pw");

        // 목이 아니라 실제 변환 결과를 본다 — 민감 필드가 새지 않는지도 DTO 필드 구성으로 보장된다
        assertThat(dto.getId()).isEqualTo(user.getId());
        assertThat(dto.getEmail()).isEqualTo("user@test.com");
        assertThat(dto.getName()).isEqualTo("홍길동");
        verify(authenticationManager).authenticate(any());
    }

    @Test
    @DisplayName("로그인 - 인증은 통과했는데 사용자 조회가 비면 401 (인증/조회 경로 불일치 방어)")
    void loginWithMissingUserAfterAuthIsUnauthorized() {
        given(userService.findByEmail("user@test.com")).willReturn(Optional.empty());

        assertThatThrownBy(() -> service.login("user@test.com", "raw-pw"))
                .isInstanceOf(ResponseStatusException.class)
                .extracting(e -> ((ResponseStatusException) e).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // ===== 비밀번호 변경 =====

    @Test
    @DisplayName("비밀번호 변경 - 현재 비밀번호가 틀리면 거부하고 저장하지 않는다")
    void changePasswordWithWrongCurrentPasswordIsRejected() {
        User user = localUser();
        given(userService.findByEmail("user@test.com")).willReturn(Optional.of(user));
        given(passwordEncoder.matches("wrong-pw", "encoded-pw")).willReturn(false);

        assertThatThrownBy(() -> service.changePassword("user@test.com", "wrong-pw", "new-pw"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("현재 비밀번호가 올바르지 않습니다");
        // 핵심: 세션만 탈취한 공격자가 현재 비번 없이 계정을 영구 탈취하지 못해야 한다
        verify(userService, never()).updateUser(any());
        assertThat(user.getPassword()).isEqualTo("encoded-pw");
    }

    @Test
    @DisplayName("비밀번호 변경 - 현재 비밀번호가 맞으면 새 비밀번호를 암호화해 저장한다")
    void changePasswordEncodesNewPassword() {
        User user = localUser();
        given(userService.findByEmail("user@test.com")).willReturn(Optional.of(user));
        given(passwordEncoder.matches("raw-pw", "encoded-pw")).willReturn(true);
        given(passwordEncoder.encode("new-pw")).willReturn("encoded-new-pw");

        service.changePassword("user@test.com", "raw-pw", "new-pw");

        // 평문이 그대로 들어가면 안 된다
        assertThat(user.getPassword()).isEqualTo("encoded-new-pw");
        // saveUser 는 비밀번호를 한 번 더 암호화하므로 이미 암호화한 값에는 쓰지 않는다
        verify(userService).updateUser(user);
    }

    @Test
    @DisplayName("비밀번호 변경 - 존재하지 않는 사용자면 거부한다")
    void changePasswordForUnknownUserIsRejected() {
        given(userService.findByEmail("nobody@test.com")).willReturn(Optional.empty());

        assertThatThrownBy(() -> service.changePassword("nobody@test.com", "raw-pw", "new-pw"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("사용자를 찾을 수 없습니다");
        verifyNoInteractions(passwordEncoder);
    }

    // ===== 탈퇴 =====

    @Test
    @DisplayName("탈퇴 - 행을 지우지 않고 익명화한다(FK 20개 테이블 보존 + 이메일 점유 해제)")
    void withdrawAnonymizesInsteadOfDeleting() {
        User user = localUser();
        given(userService.findByEmail("user@test.com")).willReturn(Optional.of(user));

        service.withdraw("user@test.com");

        assertThat(user.isEnabled()).isFalse();
        // 익명화가 빠지면 enabled=false 만 남아 그 이메일이 영구 점유된다(재가입 불가)
        assertThat(user.getEmail()).isNotEqualTo("user@test.com");
        assertThat(user.getPassword()).isNull();
        verify(userService).saveUser(user);
    }

    @Test
    @DisplayName("탈퇴 - 소셜 연동 행을 지운다(같은 소셜 계정으로 탈퇴 계정에 다시 로그인 방지)")
    void withdrawUnlinksSocialAccounts() {
        User user = localUser();
        given(userService.findByEmail("user@test.com")).willReturn(Optional.of(user));

        service.withdraw("user@test.com");

        // 남겨두면 OAuth2UserService 가 (provider, providerId)로 이 계정을 먼저 찾아낸다
        verify(socialAccountRepository).deleteByUser(user);
    }

    @Test
    @DisplayName("탈퇴 - 구독이 있으면 막지 않고 즉시 해지한 뒤 익명화한다")
    void withdrawCancelsActiveSubscriptionImmediately() {
        User user = localUser();
        given(userService.findByEmail("user@test.com")).willReturn(Optional.of(user));

        service.withdraw("user@test.com");

        // 예전에는 400 으로 막았는데, 해지가 말일 해지 예약이라 만료일까지 상태가 ACTIVE 로 남아
        // 사용자가 탈퇴 조건을 스스로 만족시킬 방법이 없었다
        verify(membershipCommandService).cancelImmediatelyForWithdrawal(1L);
        assertThat(user.isEnabled()).isFalse();
        assertThat(user.getEmail()).isNotEqualTo("user@test.com");
        verify(userService).saveUser(user);
    }

    @Test
    @DisplayName("탈퇴 - 구독이 없는 사용자도 정상적으로 탈퇴된다")
    void withdrawWithoutSubscriptionSucceeds() {
        User user = localUser();
        given(userService.findByEmail("user@test.com")).willReturn(Optional.of(user));
        // cancelImmediatelyForWithdrawal 은 구독이 없으면 아무것도 하지 않고 리턴한다(예외 없음)

        service.withdraw("user@test.com");

        verify(membershipCommandService).cancelImmediatelyForWithdrawal(1L);
        assertThat(user.isEnabled()).isFalse();
        verify(userService).saveUser(user);
    }

    @Test
    @DisplayName("탈퇴 - 구독 즉시 해지가 익명화보다 먼저 일어난다(주인 잃은 계정에 해지 방지)")
    void withdrawCancelsSubscriptionBeforeAnonymizing() {
        User user = localUser();
        given(userService.findByEmail("user@test.com")).willReturn(Optional.of(user));

        service.withdraw("user@test.com");

        // 익명화가 먼저 일어나면 구독 해지가 withdrawn-{id}@withdrawn.invalid 계정에 걸린다
        InOrder order = inOrder(membershipCommandService, socialAccountRepository, userService);
        order.verify(membershipCommandService).cancelImmediatelyForWithdrawal(1L);
        order.verify(socialAccountRepository).deleteByUser(user);
        order.verify(userService).saveUser(user);
    }

    @Test
    @DisplayName("탈퇴 - 존재하지 않는 사용자면 거부한다")
    void withdrawForUnknownUserIsRejected() {
        given(userService.findByEmail("nobody@test.com")).willReturn(Optional.empty());

        assertThatThrownBy(() -> service.withdraw("nobody@test.com"))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("사용자를 찾을 수 없습니다");
        verify(userService, never()).saveUser(any());
        verifyNoInteractions(socialAccountRepository);
    }

    // ===== 중복 확인 =====

    @Test
    @DisplayName("중복 확인 - 조회 결과를 그대로 전달한다")
    void checkEmailDuplicateDelegates() {
        given(userService.existsByEmail("user@test.com")).willReturn(true);

        assertThat(service.checkEmailDuplicate("user@test.com")).isTrue();
    }
}
