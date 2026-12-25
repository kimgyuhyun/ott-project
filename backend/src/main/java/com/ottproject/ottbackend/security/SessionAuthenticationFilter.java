package com.ottproject.ottbackend.security;

import com.ottproject.ottbackend.entity.User;
import com.ottproject.ottbackend.repository.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.util.Collections;
import lombok.RequiredArgsConstructor;
import org.springframework.lang.NonNull;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * SessionAuthenticationFilter
 *
 * 큰 흐름
 * - HttpSession 에 저장된 userEmail 로 사용자를 조회하고,
 *   Spring Security 컨텍스트에 인증 정보를 설정한다.
 * - 이렇게 하면 세션 기반 로그인 후 보호된 엔드포인트도 Security 에서 인증된 것으로 인식한다.
 * - 로그인한 지 LOGIN_LIFETIME 이 지난 세션은 여기서 끝낸다. Redis 의 세션 만료는 요청이 올 때마다 늘어나서,
 *   계속 쓰이는 세션은 저절로 끝나지 않는다.
 */
@Component
@RequiredArgsConstructor
public class SessionAuthenticationFilter extends OncePerRequestFilter {

    /** 로그인 시각(에포크 밀리초)을 담는 세션 속성. 이메일·소셜 로그인이 성공할 때 넣는다. */
    public static final String LOGIN_AT_ATTRIBUTE = "loginAt";

    private final UserRepository userRepository;

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain)
            throws ServletException, IOException {
        HttpSession session = request.getSession(false);
        // 아래 "이미 인증된 경우" 조건보다 먼저 본다. 로그인한 세션에는 인증 정보가 저장돼 있어 늘 그 조건에 걸린다.
        if (session != null && isLoginExpired(session)) {
            session.invalidate();
            SecurityContextHolder.clearContext(); // 세션에서 이미 읽은 인증 정보도 버린다
            session = null;
        }

        // 이미 인증된 경우는 통과
        if (SecurityContextHolder.getContext().getAuthentication() == null) {
            if (session != null) {
                Object emailObj = session.getAttribute("userEmail");
                if (emailObj instanceof String email && !email.isEmpty()) {
                    Object roleObj = session.getAttribute("userRole");
                    String roleName = (roleObj instanceof String r && !r.isEmpty()) ? r : null;
                    if (roleName == null) {
                        // 폴백: 새 속성이 없는 기존 세션(배포 시점에 이미 로그인해 있던 사용자)은 조회 후 세션에 채워 넣는다.
                        User user = userRepository.findByEmail(email).orElse(null);
                        if (user != null) {
                            roleName = user.getRole().name();
                            session.setAttribute("userId", user.getId());
                            session.setAttribute("userRole", roleName);
                        }
                    }
                    if (roleName != null) {
                        GrantedAuthority authority = new SimpleGrantedAuthority("ROLE_" + roleName);
                        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(
                                email, null, Collections.singletonList(authority));
                        SecurityContextHolder.getContext().setAuthentication(auth);
                    }
                }
            }
        }

        filterChain.doFilter(request, response);
    }

    /** 로그인 시각이 없는 세션(이 속성이 생기기 전에 로그인했거나 비로그인)은 만들어진 시각으로 센다. */
    private boolean isLoginExpired(HttpSession session) {
        long startedAt =
                session.getAttribute(LOGIN_AT_ATTRIBUTE) instanceof Long loginAt ? loginAt : session.getCreationTime();
        return System.currentTimeMillis() - startedAt >= UserSessionRegistry.LOGIN_LIFETIME.toMillis();
    }
}
