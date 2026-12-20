package com.ottproject.ottbackend.service;

import com.ottproject.ottbackend.exception.ConcurrentStreamLimitException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class PlaybackSlotService {
    private static final RedisScript<Long> ACQUIRE = new DefaultRedisScript<>(
            """
            local time = redis.call('TIME')
            local now = time[1] * 1000 + math.floor(time[2] / 1000)
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
            if not redis.call('ZSCORE', KEYS[1], ARGV[1])
                and redis.call('ZCARD', KEYS[1]) >= tonumber(ARGV[2]) then
                return 0
            end
            redis.call('ZADD', KEYS[1], now + tonumber(ARGV[3]), ARGV[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """,
            Long.class);

    private final StringRedisTemplate redis;
    private final MembershipEligibilityService eligibility;

    public void acquire(Long userId, String sessionId, String playbackId) {
        acquire(userId, sessionId, playbackId, Duration.ofSeconds(90));
    }

    void acquire(Long userId, String sessionId, String playbackId, Duration ttl) {
        String member = member(sessionId, playbackId);
        int limit = eligibility.concurrentStreams(userId);
        Long allowed = redis.execute(
                ACQUIRE, List.of(key(userId)), member, Integer.toString(limit), Long.toString(ttl.toMillis()));
        if (!Long.valueOf(1).equals(allowed)) {
            throw new ConcurrentStreamLimitException(limit);
        }
    }

    public void release(Long userId, String sessionId, String playbackId) {
        redis.opsForZSet().remove(key(userId), member(sessionId, playbackId));
    }

    private static String key(Long userId) {
        return "ott:playback:slots:v1:" + userId;
    }

    private static String member(String sessionId, String playbackId) {
        String id = "default";
        if (playbackId != null) {
            try {
                id = UUID.fromString(playbackId).toString();
                if (!id.equalsIgnoreCase(playbackId)) {
                    throw new IllegalArgumentException();
                }
            } catch (IllegalArgumentException ex) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "잘못된 playbackId");
            }
        }
        try {
            return HexFormat.of()
                            .formatHex(MessageDigest.getInstance("SHA-256")
                                    .digest(sessionId.getBytes(StandardCharsets.UTF_8)))
                    + ":" + id;
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", ex);
        }
    }
}
