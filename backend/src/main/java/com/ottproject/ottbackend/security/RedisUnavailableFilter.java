package com.ottproject.ottbackend.security;

import com.ottproject.ottbackend.exception.RedisUnavailable;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.lang.NonNull;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;

/** 세션 필터에서 발생한 Redis 장애도 공통 API 오류 응답으로 변환한다. */
@Component
@Order(SessionRepositoryFilter.DEFAULT_ORDER - 1)
public class RedisUnavailableFilter extends OncePerRequestFilter {
    private final HandlerExceptionResolver resolver;

    public RedisUnavailableFilter(@Qualifier("handlerExceptionResolver") HandlerExceptionResolver resolver) {
        this.resolver = resolver;
    }

    @Override
    protected void doFilterInternal(
            @NonNull HttpServletRequest request, @NonNull HttpServletResponse response, @NonNull FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } catch (ServletException | RuntimeException ex) {
            if (!RedisUnavailable.isUnavailable(ex) || response.isCommitted()) {
                throw ex;
            }
            response.resetBuffer();
            if (resolver.resolveException(request, response, null, ex) == null) {
                throw ex;
            }
        }
    }
}
