package com.ottproject.ottbackend.config;

import com.ottproject.ottbackend.handler.OAuth2AuthFailureHandler;
import com.ottproject.ottbackend.handler.OAuth2AuthSuccessHandler;
import com.ottproject.ottbackend.security.OriginValidationFilter;
import com.ottproject.ottbackend.security.SessionAuthenticationFilter;
import com.ottproject.ottbackend.service.LocalUserDetailsService;
import com.ottproject.ottbackend.service.OAuth2UserService;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Spring Security 설정 클래스
 * 웹 애플리케이션의 보안 설정을 담당
 *
 * 주요 기능:
 * 1. 비밀번호 암호화 설정 (BCrypt)
 * 2. HTTP 요청 인증/인가 설정
 * 3. OAuth2 소셜 로그인 설정 (Google, Kakao, Naver)
 * 4. 기존 이메일 로그인과 소셜 로그인 통합 관리
 * 5. 세션 관리 설정
 * 6. CSRF, HTTP Basic 인증 설정
 */
@Configuration // spring 설정 클래스
@EnableWebSecurity // spring security 활성화
@RequiredArgsConstructor // final 필드에 대한 생성자 자동 생성 (의존성 주입용)
public class SecurityConfig {

    private final LocalUserDetailsService localUserDetailsService; // 기존 이메일 로그인용 사용자 서비스 주입
    private final OAuth2UserService OAuth2UserService; // OAuth2 소셜 로그인용 사용자 서비스 주입
    private final OAuth2AuthFailureHandler oAuth2AuthFailureHandler; // OAuth2 성공 핸들러 주입
    private final OAuth2AuthSuccessHandler oAuth2AuthSuccessHandler; // OAuth2 실패 핸들러 주입
    private final SessionAuthenticationFilter sessionAuthenticationFilter; // 세션 인증 필터 주입

    @Bean // PasswordEncoder Bean 등록
    public PasswordEncoder passwordEncoder() { // 비밀번호 암호화를 위한 BCrypt 인코더
        return new BCryptPasswordEncoder();
    }

    /**
     * AuthenticationManager Bean 등록
     * - 로컬 로그인을 Spring Security 표준 인증 흐름에 위임하기 위해 노출한다.
     * - 컨텍스트의 UserDetailsService(LocalUserDetailsService) + PasswordEncoder(BCrypt)를 사용하는
     *   DaoAuthenticationProvider 가 자동 구성되어, 비밀번호/계정 상태 검증을 표준 규칙으로 처리한다.
     */
    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration configuration) throws Exception {
        return configuration.getAuthenticationManager();
    }

    /**
     * 허용 오리진 목록(단일 소스). CORS 와 CSRF(Origin 검증 필터)가 같은 값을 쓴다.
     * 운영에선 APP_CORS_ALLOWED_ORIGINS(=https://laputa.kozow.com)로 덮어쓴다.
     */
    private List<String> resolveAllowedOrigins() {
        return org.springframework.util.StringUtils.commaDelimitedListToSet(
                        System.getProperty(
                                "app.cors.allowed-origins",
                                System.getenv()
                                        .getOrDefault(
                                                "APP_CORS_ALLOWED_ORIGINS",
                                                "http://localhost,http://localhost:3000,http://127.0.0.1,http://127.0.0.1:3000")))
                .stream()
                .toList();
    }

    /**
     * CORS 설정 Bean
     */
    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(resolveAllowedOrigins());
        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "OPTIONS"));
        configuration.setAllowedHeaders(Arrays.asList("*"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", configuration);
        return source;
    }

    /**
     * Spring Security 필터 체인 설정
     * 웹 애플리케이션의 모든 보안 설정을 담당
     *
     * @param http HttpSecurity 객체
     * @return SecurityFilterChain 설정된 보안 필터 체인
     * @throws Exception 설정 중 발생할 수 있는 예외
     */
    @Bean // securityFilterChain Bean 등록
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http.cors(cors -> cors.configurationSource(corsConfigurationSource())) // CORS 설정 적용
                .csrf(csrf -> {
                    boolean csrfEnabled = Boolean.parseBoolean(System.getProperty(
                            "app.security.csrf.enabled",
                            System.getenv().getOrDefault("APP_SECURITY_CSRF_ENABLED", "false")));
                    if (csrfEnabled) {
                        // 더블 서브밋 쿠키 패턴: 서버가 XSRF-TOKEN 쿠키를 내려주고,
                        // 프론트(SPA/fetch)가 그 값을 X-XSRF-TOKEN 헤더로 되돌려 보내면 검증한다.
                        // SPA 에서 JS 로 토큰을 읽어 헤더에 실어야 하므로 HttpOnly=false 로 발급한다.
                        csrf.csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                                // 서버-서버 호출/리다이렉트 콜백은 CSRF 토큰을 보낼 수 없으므로 예외 처리
                                .ignoringRequestMatchers(
                                        "/api/payments/webhook",
                                        "/api/payments/*/webhook", // 결제 PG 웹훅(서버→서버)
                                        "/oauth2/**",
                                        "/login/oauth2/**",
                                        "/api/oauth2/**" // OAuth2 인가/콜백
                                        );
                    } else {
                        // 기본값: CSRF 비활성화. 세션 쿠키의 SameSite=Lax 로 교차 사이트 위조 요청을 1차 방어한다.
                        // (프론트가 fetch 기반이라 X-XSRF-TOKEN 헤더 전송 적용 전까지는 비활성 유지)
                        csrf.disable();
                    }
                }) // 환경 변수/시스템 프로퍼티(APP_SECURITY_CSRF_ENABLED)로 전환
                .authorizeHttpRequests(
                        auth -> auth.requestMatchers("/api/auth/logout-all")
                                .authenticated() // 끊을 세션의 주인을 알아야 하므로 인증 필요
                                .requestMatchers("/api/auth/**")
                                .permitAll() // 모든 인증 관련 경로 허용
                                .requestMatchers("/oauth2/**")
                                .permitAll() // OAuth2 관련 경로 허용 (소셜 로그인)
                                .requestMatchers("/login/oauth2/authorization/**")
                                .permitAll() // OAuth2 인가 요청 허용
                                .requestMatchers("/login/oauth2/code/**")
                                .permitAll() // OAuth2 콜백 URL 허용
                                .requestMatchers("/api/oauth2/**")
                                .permitAll() // OAuth2 API 엔드포인트 허용
                                .requestMatchers("/oauth2/success")
                                .permitAll() // OAuth2 성공 페이지 허용
                                .requestMatchers("/oauth2/failure")
                                .permitAll() // OAuth2 실패 페이지 허용
                                .requestMatchers("/api/episodes/*/skips")
                                .permitAll() // 스킵 메타 조회 공개
                                .requestMatchers("/api/episodes/*/skips/track")
                                .permitAll() // 스킵 사용 로깅 공개
                                .requestMatchers("/api/episodes/*/next")
                                .permitAll() // 다음 에피소드 조회 공개
                                .requestMatchers("/api/episodes/*/stream-url")
                                .authenticated() // 스트림 URL은 인증 필요
                                .requestMatchers("/api/playback/heartbeat", "/api/playback/release")
                                .authenticated() // 시청 자리 갱신과 반납은 인증 필요
                                .requestMatchers("/api/episodes/*/progress")
                                .authenticated() // 진행률은 인증 필요
                                .requestMatchers("/api/episodes/progress")
                                .authenticated() // 벌크 진행률은 인증 필요
                                .requestMatchers("/api/episodes/mypage/**")
                                .authenticated() // 마이페이지는 인증 필요
                                .requestMatchers("/api/admin/public/**")
                                .permitAll() // Admin 공개 컨텐츠
                                .requestMatchers(HttpMethod.GET, "/api/anime/**")
                                .permitAll() // 애니메이션·리뷰 조회 공개 (인증 없이 접근 가능)
                                .requestMatchers(HttpMethod.POST, "/api/anime/activity")
                                .permitAll() // 비로그인 화면에서도 보내는 활동 기록
                                .requestMatchers("/api/memberships/plans")
                                .permitAll() // 멤버십 플랜 조회 공개 (인증 없이 접근 가능)
                                .requestMatchers("/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**")
                                .permitAll() // OpenAPI
                                .requestMatchers("/")
                                .permitAll() // 루트 경로 허용 (헬스체크용)
                                .requestMatchers("/health")
                                .permitAll() // 헬스체크 경로 허용
                                .requestMatchers("/actuator/health")
                                .permitAll() // Spring Actuator 헬스체크 (모니터링용)
                                .requestMatchers("/actuator/prometheus")
                                .permitAll() // Prometheus 스크레이프용 (도커 내부망 전용, nginx 미공개)
                                // /actuator/prometheus 가 500 일 때 어느 메트릭이 깨졌는지 찾는 진단용.
                                // 그 엔드포인트는 메트릭 하나가 잘못된 값을 내면 통째로 실패해서
                                // 이름조차 알 수 없다(2026-09-03 실측: FunctionCounter 가 -148.0 을
                                // 반환해 892줄이 36분간 사라졌고 끝내 특정하지 못했다).
                                // 이쪽은 레지스트리를 JSON 으로 직접 읽어 그 검증을 거치지 않는다.
                                // 도달 범위는 위 두 줄과 같다 - 8090 은 루프백+internal 이고 nginx 가
                                // 공개하지 않는다. 노출 목록은 application-prod.yml 에 함께 있다.
                                .requestMatchers("/actuator/metrics", "/actuator/metrics/**")
                                .permitAll() // 메트릭 진단용 (도커 내부망 전용, nginx 미공개)
                                .requestMatchers("/api/search/**")
                                .permitAll() // 검색(자동완성/본검색) 익명 허용
                                .requestMatchers("/api/payments/webhook", "/api/payments/*/webhook")
                                .permitAll() // 결제 웹훅은 인증 없이 수신
                                .requestMatchers("/api/admin/contents/**")
                                .hasRole("ADMIN") // Admin DB 관리 전용
                                .requestMatchers("/api/admin/stats/**")
                                .hasRole("ADMIN") // 관리자 통계/감사 로그 조회 전용
                                .requestMatchers("/api/admin/anime/**")
                                .hasRole("ADMIN") // 애니메이션 동기화(단일/대량) 관리자 전용
                                .requestMatchers("/api/admin/**")
                                .hasRole("ADMIN") // 그 외 모든 admin 작업(환불 구독 정리 등) 관리자 전용
                                .requestMatchers(
                                        HttpMethod.GET, "/api/reviews/*/comments", "/api/reviews/*/comments/*/replies")
                                .permitAll() // 댓글·답글 조회는 누구나 접근 가능
                                .requestMatchers(
                                        HttpMethod.GET,
                                        "/api/episodes/*/comments",
                                        "/api/episodes/*/comments/*/replies")
                                .permitAll() // 에피소드 댓글·답글 조회는 누구나 접근 가능
                                .anyRequest()
                                .authenticated() // 그 외 모든 요청은 인증 필요
                        )
                .formLogin(form -> form.disable()) // 기본 로그인 폼 비활성화 (REST API용)
                .httpBasic(basic -> basic.disable()) // HTTP Basic 인증 비활성화

                // REST API: 인증 필요 시 HTML 리다이렉트 대신 401 JSON 반환
                .requestCache(cache -> cache.disable())
                .exceptionHandling(e -> e.authenticationEntryPoint((request, response, ex) -> {
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"code\":\"UNAUTHORIZED\",\"message\":\"Authentication required\"}");
                }))

                // OAuth2 소셜 로그인 설정
                .oauth2Login(oauth2 -> oauth2.authorizationEndpoint(
                                a -> a.baseUri("/login/oauth2/authorization")) // 인가 엔드포인트 baseUri 일치
                        .successHandler(oAuth2AuthSuccessHandler) // OAuth2 로그인 성공 시 처리할 핸들러
                        .failureHandler(oAuth2AuthFailureHandler) // OAuth2 로그인 실패 시 처리할 핸들러
                        .userInfoEndpoint(
                                userInfo -> userInfo.userService(OAuth2UserService) // OAuth2 사용자 정보 처리 서비스
                                ))
                .userDetailsService(localUserDetailsService) // 기존 이메일 로그인용 customUserDetailService 등록
                // CSRF 추가 방어(오리진 검증): 상태변경 요청의 출처가 우리 도메인인지 확인. 기본 방어는 SameSite=Lax.
                // SameSite 판정은 브라우저 구현과 공개 목록(Public Suffix List)에 달려 있어 서버에서도 확인한다.
                // APP_SECURITY_ORIGIN_CHECK_ENABLED=false 로 즉시 끌 수 있는 킬스위치 제공(기본 ON).
                .addFilterBefore(
                        new OriginValidationFilter(
                                new HashSet<>(resolveAllowedOrigins()),
                                Boolean.parseBoolean(System.getProperty(
                                        "app.security.origin-check.enabled",
                                        System.getenv().getOrDefault("APP_SECURITY_ORIGIN_CHECK_ENABLED", "true")))),
                        UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(sessionAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build(); // 설정된 securityFilterChain 반환
    }
}
