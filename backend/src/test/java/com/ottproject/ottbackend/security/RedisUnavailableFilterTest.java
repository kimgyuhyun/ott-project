package com.ottproject.ottbackend.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ottproject.ottbackend.exception.GlobalExceptionHandler;
import io.lettuce.core.RedisCommandTimeoutException;
import jakarta.servlet.ServletException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.session.MapSession;
import org.springframework.session.SessionRepository;
import org.springframework.session.web.http.HttpSessionIdResolver;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.web.servlet.ModelAndView;

class RedisUnavailableFilterTest {
    private final GlobalExceptionHandler advice = new GlobalExceptionHandler();
    private final RedisUnavailableFilter filter =
            new RedisUnavailableFilter((request, response, handler, exception) -> {
                var error = advice.handleAny(exception, request);
                response.setStatus(error.getStatusCode().value());
                response.setHeader(HttpHeaders.RETRY_AFTER, error.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
                return new ModelAndView();
            });

    @Test
    @SuppressWarnings("unchecked")
    void sessionLookupTimeoutReturns503WithoutRetryingRepository() throws Exception {
        SessionRepository<MapSession> repository = mock(SessionRepository.class);
        HttpSessionIdResolver resolver = mock(HttpSessionIdResolver.class);
        SessionRepositoryFilter<MapSession> sessionFilter = new SessionRepositoryFilter<>(repository);
        sessionFilter.setHttpSessionIdResolver(resolver);
        when(resolver.resolveSessionIds(org.mockito.ArgumentMatchers.any())).thenReturn(List.of("test-session"));
        when(repository.findById("test-session"))
                .thenThrow(new QueryTimeoutException("Redis timeout", new RedisCommandTimeoutException("timeout")));
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(
                new MockHttpServletRequest(),
                response,
                (request, result) -> sessionFilter.doFilter(
                        request, result, (wrapped, ignored) -> ((jakarta.servlet.http.HttpServletRequest) wrapped)
                                .getSession(false)));
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        verify(repository).findById("test-session");
    }

    @Test
    void unrelatedTimeoutIsNotRedisUnavailable() {
        assertThatThrownBy(() -> filter.doFilter(
                        new MockHttpServletRequest(), new MockHttpServletResponse(), (request, response) -> {
                            throw new ServletException(new QueryTimeoutException("DB timeout"));
                        }))
                .isInstanceOf(ServletException.class);
    }
}
