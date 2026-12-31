package com.ottproject.ottbackend.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.lang.NonNull;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * OriginValidationFilter — CSRF 방어(오리진 검증 방식)
 *
 * 기본 방어는 세션 쿠키의 SameSite=Lax 이고, 이 필터는 그 위에 얹는 서버측 추가 방어다.
 *
 * 배경(이 방식을 고른 이유):
 * - 이 서비스는 공용 동적 DNS(laputa.kozow.com) 위에 있다. kozow.com 은 Public Suffix List 에
 *   있으므로, 이 목록을 반영한 브라우저는 남의 evil.kozow.com 을 cross-site 로 보고
 *   위조 POST 에 세션 쿠키를 보내지 않는다.
 * - 다만 이 판정은 브라우저 구현과 공개 목록에 달려 있고, Lax 는 최상위 이동 GET 에는 쿠키를 보낸다.
 *   그래서 요청의 출처(Origin, 없으면 Referer)가 우리 도메인인지 서버가 직접 확인한다.
 *   표준 CSRF 토큰보다 무상태·저결합이라 유지보수도 가볍다.
 *
 * 오작동 방지 원칙:
 * - 안전 메서드(GET/HEAD/OPTIONS/TRACE)는 검사하지 않는다. 다만 스트림 URL의 GET/HEAD는 시청 자리를 갱신하므로 검사한다.
 * - Origin/Referer 가 둘 다 없어도 403. 출처를 확인할 수 없는 상태 변경 요청은 통과시킬 근거가 없다.
 *   브라우저는 상태 변경 요청에 Origin 을 붙이므로 정상 사용자는 막히지 않는다. 프론트 SSR 의
 *   백엔드 호출은 GET 뿐이고, k6 부하 테스트는 Origin 을 명시로 보낸다(loadtest/main.js).
 * - 출처가 있는데 우리 도메인이 아니어도 403. 이게 실제 공격 시그니처다.
 * - 결제 웹훅 경로는 명시적으로도 건너뛴다(오검지가 결제 확정을 깨면 치명적).
 */
public class OriginValidationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(OriginValidationFilter.class);

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final Set<String> allowedOrigins;
    private final boolean enabled;

    public OriginValidationFilter(Set<String> allowedOrigins, boolean enabled) {
        this.allowedOrigins = allowedOrigins;
        this.enabled = enabled;
    }

    @Override
    protected boolean shouldNotFilter(@NonNull HttpServletRequest request) {
        if (!enabled) return true;
        String path = request.getServletPath();
        boolean streamSlot = path != null
                && path.matches("/api/episodes/[^/]+/stream-url")
                && ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()));
        if (SAFE_METHODS.contains(request.getMethod()) && !streamSlot) return true;
        // 결제 웹훅(서버→서버)은 브라우저 오리진이 없고, 오검지 시 결제 확정이 깨지므로 제외
        return path != null
                && (path.equals("/api/payments/webhook")
                        || (path.startsWith("/api/payments/") && path.endsWith("/webhook")));
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain)
            throws ServletException, IOException {
        String source = request.getHeader("Origin");
        if (source == null) {
            source = originOf(request.getHeader("Referer")); // Origin 없으면 Referer 로 폴백
        }

        // 출처가 없거나 우리 도메인이 아니면 차단.
        if (source == null || !allowedOrigins.contains(source)) {
            log.warn(
                    "CSRF(origin) 차단: method={} path={} origin={}",
                    request.getMethod(),
                    request.getRequestURI(),
                    source);
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"code\":\"FORBIDDEN\",\"message\":\"Invalid request origin\"}");
            return;
        }

        filterChain.doFilter(request, response);
    }

    /** Referer(전체 URL)에서 scheme://host[:port] 만 뽑아 Origin 형태로 정규화. 파싱 실패 시 null. */
    private static String originOf(String referer) {
        if (referer == null || referer.isBlank()) return null;
        try {
            URI u = URI.create(referer);
            if (u.getScheme() == null || u.getHost() == null) return null;
            String origin = u.getScheme() + "://" + u.getHost();
            if (u.getPort() != -1) origin = origin + ":" + u.getPort();
            return origin;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
