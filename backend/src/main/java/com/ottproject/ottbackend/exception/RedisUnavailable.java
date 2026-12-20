package com.ottproject.ottbackend.exception;

import io.lettuce.core.RedisCommandTimeoutException;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.RedisException;
import org.springframework.data.redis.RedisConnectionFailureException;

/** 연결 단절과 응답 시간 초과만 일시적인 Redis 장애로 분류한다. */
public final class RedisUnavailable {
    private RedisUnavailable() {}

    public static boolean isUnavailable(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof RedisConnectionFailureException
                    || cause instanceof RedisConnectionException
                    || cause instanceof RedisCommandTimeoutException
                    // Lettuce REJECT_COMMANDS 는 별도 예외 타입 없이 이 메시지를 반환한다.
                    || (cause.getClass() == RedisException.class
                            && "Currently not connected. Commands are rejected.".equals(cause.getMessage()))) {
                return true;
            }
        }
        return false;
    }
}
