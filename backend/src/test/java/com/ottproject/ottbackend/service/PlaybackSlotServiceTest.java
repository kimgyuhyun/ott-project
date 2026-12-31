package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.ottproject.ottbackend.controller.EpisodeController;
import com.ottproject.ottbackend.controller.PlaybackController;
import com.ottproject.ottbackend.exception.ConcurrentStreamLimitException;
import com.ottproject.ottbackend.exception.GlobalExceptionHandler;
import com.ottproject.ottbackend.util.SecurityUtil;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers(disabledWithoutDocker = true)
@Tag("testcontainers")
class PlaybackSlotServiceTest {
    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    private LettuceConnectionFactory connection;
    private LettuceConnectionFactory secondConnection;
    private StringRedisTemplate redis;
    private PlaybackSlotService slots;
    private PlaybackSlotService secondSlots;
    private MembershipEligibilityService eligibility;

    @BeforeEach
    void setUp() {
        connection = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        secondConnection = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        connection.afterPropertiesSet();
        secondConnection.afterPropertiesSet();
        redis = new StringRedisTemplate(connection);
        redis.delete(List.of("ott:playback:slots:v1:1", "ott:playback:slots:v1:2"));
        eligibility = mock(MembershipEligibilityService.class);
        when(eligibility.concurrentStreams(1L)).thenReturn(1);
        when(eligibility.concurrentStreams(2L)).thenReturn(4);
        slots = new PlaybackSlotService(redis, eligibility);
        secondSlots = new PlaybackSlotService(new StringRedisTemplate(secondConnection), eligibility);
    }

    @AfterEach
    void tearDown() {
        connection.destroy();
        secondConnection.destroy();
    }

    @Test
    void samePlaybackRenewsAndDifferentSessionsAreIndependent() {
        String id = UUID.randomUUID().toString();
        slots.acquire(1L, "session-one", id);
        secondSlots.acquire(1L, "session-one", id);
        assertThatThrownBy(() -> slots.acquire(1L, "session-two", id))
                .isInstanceOf(ConcurrentStreamLimitException.class);
        slots.release(1L, "session-two", id);
        assertThatThrownBy(() -> slots.acquire(1L, "session-two", id))
                .isInstanceOf(ConcurrentStreamLimitException.class);
        slots.acquire(2L, "session-two", id);
        slots.release(1L, "session-one", id);
        slots.release(1L, "session-one", id);
        slots.acquire(1L, "session-two", id);
    }

    @Test
    void legacyDefaultAndInvalidId() {
        slots.acquire(1L, "a", null);
        slots.acquire(1L, "a", null);
        assertThatThrownBy(() -> slots.acquire(1L, "b", null)).isInstanceOf(ConcurrentStreamLimitException.class);
        assertThatThrownBy(() -> slots.acquire(1L, "a", "1-1-1-1-1")).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void expiredSlotIsRemovedWhileOtherSlotKeepsKeyAlive() {
        String key = "ott:playback:slots:v1:2";
        for (int i = 0; i < 3; i++) {
            slots.acquire(2L, "a", UUID.randomUUID().toString());
        }
        Set<String> liveSlots = redis.opsForZSet().range(key, 0, -1);
        // 만료 판정은 Redis 서버 시각으로 하므로, 테스트 쪽 시계에 기대지 않도록 이미 만료된 자리를 직접 넣는다.
        redis.opsForZSet().add(key, "expired", 1);
        assertThat(redis.opsForZSet().size(key)).isEqualTo(4);
        redis.expire(key, 10, TimeUnit.SECONDS);

        slots.acquire(2L, "b", UUID.randomUUID().toString());

        assertThat(redis.opsForZSet().range(key, 0, -1))
                .hasSize(4)
                .containsAll(liveSlots)
                .doesNotContain("expired");
        assertThat(redis.getExpire(key)).isGreaterThan(10);
    }

    @Test
    void downgradeAllowsExistingPlaybackOnly() {
        String id = UUID.randomUUID().toString();
        slots.acquire(2L, "a", id);
        slots.acquire(2L, "b", id);
        when(eligibility.concurrentStreams(2L)).thenReturn(1);
        slots.acquire(2L, "a", id);
        assertThatThrownBy(() -> slots.acquire(2L, "c", id)).isInstanceOf(ConcurrentStreamLimitException.class);
    }

    @Test
    void memberContainsSessionHashInsteadOfRawSession() {
        slots.acquire(1L, "session-one", null);
        assertThat(redis.opsForZSet().range("ott:playback:slots:v1:1", 0, -1))
                .singleElement()
                .asString()
                .matches("[a-f0-9]{64}:default");
    }

    @Test
    void concurrentRequestsNeverExceedLimit() throws Exception {
        for (int round = 0; round < 5; round++) {
            redis.delete("ott:playback:slots:v1:2");
            try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
                CountDownLatch ready = new CountDownLatch(20);
                CountDownLatch start = new CountDownLatch(1);
                List<Future<Boolean>> results = new ArrayList<>();
                for (int i = 0; i < 20; i++) {
                    PlaybackSlotService service = i % 2 == 0 ? slots : secondSlots;
                    results.add(pool.submit(() -> {
                        ready.countDown();
                        start.await();
                        try {
                            service.acquire(2L, "session", UUID.randomUUID().toString());
                            return true;
                        } catch (ConcurrentStreamLimitException ex) {
                            return false;
                        }
                    }));
                }
                assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
                start.countDown();
                int accepted = 0;
                for (Future<Boolean> result : results) {
                    if (result.get(10, TimeUnit.SECONDS)) accepted++;
                }
                assertThat(accepted).isEqualTo(4);
                assertThat(redis.opsForZSet().size("ott:playback:slots:v1:2")).isEqualTo(4);
            }
        }
    }

    @Test
    void separateCountAndAddReproducesRace() throws Exception {
        String key = "ott:playback:slots:v1:2";
        for (int round = 0; round < 5; round++) {
            redis.delete(key);
            try (ExecutorService pool = Executors.newFixedThreadPool(20)) {
                CountDownLatch counted = new CountDownLatch(20);
                List<Future<Boolean>> results = new ArrayList<>();
                for (int i = 0; i < 20; i++) {
                    results.add(pool.submit(() -> {
                        boolean allowed = redis.opsForZSet().size(key) < 4;
                        counted.countDown();
                        if (!counted.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("count timeout");
                        if (allowed)
                            redis.opsForZSet().add(key, UUID.randomUUID().toString(), 1);
                        return allowed;
                    }));
                }
                int accepted = 0;
                for (Future<Boolean> result : results) {
                    if (result.get(10, TimeUnit.SECONDS)) accepted++;
                }
                assertThat(accepted).isEqualTo(20);
                assertThat(redis.opsForZSet().size(key)).isEqualTo(20);
            }
        }
    }

    @Test
    void apiChecksPermissionBeforeAcquiringAndReturnsLimitAndNoStore() throws Exception {
        PlayerService player = mock(PlayerService.class);
        SecurityUtil security = mock(SecurityUtil.class);
        MockHttpSession first = new MockHttpSession();
        MockHttpSession second = new MockHttpSession();
        when(security.getCurrentUserIdOrNull(first)).thenReturn(1L);
        when(security.getCurrentUserIdOrNull(second)).thenReturn(1L);
        when(security.requireCurrentUserId(first)).thenReturn(1L);
        when(security.requireCurrentUserId(second)).thenReturn(1L);
        when(player.canStream(1L, 1L)).thenReturn(true);
        when(player.getStreamUrl(1L, 1L)).thenReturn("https://example.invalid/master.m3u8");
        var mvc = MockMvcBuilders.standaloneSetup(
                        new EpisodeController(player, security, slots, mock(PaidPlaybackService.class)),
                        new PlaybackController(slots, security))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        mvc.perform(post("/api/episodes/4/stream-url").session(first)).andExpect(status().isForbidden());
        assertThat(redis.hasKey("ott:playback:slots:v1:1")).isFalse();
        mvc.perform(post("/api/episodes/1/stream-url")
                        .param("playbackId", "invalid")
                        .session(first))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/episodes/1/stream-url").session(first))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(post("/api/episodes/1/stream-url").session(second))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_STREAM_LIMIT"))
                .andExpect(jsonPath("$.limit").value(1));
        mvc.perform(post("/api/playback/heartbeat")
                        .session(second)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isConflict());
        mvc.perform(post("/api/playback/release")
                        .session(first)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/playback/heartbeat")
                        .session(second)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isOk());
    }

    @Test
    void redisFailureReturns503InsteadOfSignedUrl() throws Exception {
        PlayerService player = mock(PlayerService.class);
        SecurityUtil security = mock(SecurityUtil.class);
        MockHttpSession session = new MockHttpSession();
        when(security.getCurrentUserIdOrNull(session)).thenReturn(1L);
        when(player.canStream(1L, 1L)).thenReturn(true);
        PlaybackSlotService unavailable = mock(PlaybackSlotService.class);
        org.mockito.Mockito.doThrow(new RedisConnectionFailureException("test"))
                .when(unavailable)
                .acquire(1L, session.getId(), null);
        var mvc = MockMvcBuilders.standaloneSetup(
                        new EpisodeController(player, security, unavailable, mock(PaidPlaybackService.class)))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        mvc.perform(post("/api/episodes/1/stream-url").session(session))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"));
        org.mockito.Mockito.verify(player, org.mockito.Mockito.never()).getStreamUrl(1L, 1L);
    }

    @Test
    void lateReleaseAfterRefreshCanBeRecoveredByHeartbeat() {
        String id = UUID.randomUUID().toString();
        slots.acquire(1L, "session", id);
        secondSlots.acquire(1L, "session", id);
        slots.release(1L, "session", id);
        secondSlots.acquire(1L, "session", id);
        assertThatThrownBy(() -> slots.acquire(1L, "other-session", id))
                .isInstanceOf(ConcurrentStreamLimitException.class);
    }

    @Test
    void currentMembershipDeterminesLimitAndNonMemberGetsOne() {
        var repository = mock(com.ottproject.ottbackend.repository.MembershipSubscriptionRepository.class);
        var subscription = mock(com.ottproject.ottbackend.entity.MembershipSubscription.class);
        var plan = mock(com.ottproject.ottbackend.entity.MembershipPlan.class);
        var policy = new MembershipEligibilityService(repository);
        when(repository.findActiveEffectiveByUser(
                        org.mockito.ArgumentMatchers.eq(1L),
                        org.mockito.ArgumentMatchers.eq(
                                com.ottproject.ottbackend.enums.MembershipSubscriptionStatus.ACTIVE),
                        org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Optional.of(subscription));
        when(subscription.getMembershipPlan()).thenReturn(plan);
        when(plan.getConcurrentStreams()).thenReturn(4, 1);
        assertThat(policy.concurrentStreams(1L)).isEqualTo(4);
        assertThat(policy.concurrentStreams(1L)).isEqualTo(1);
        assertThat(policy.concurrentStreams(2L)).isEqualTo(1);
    }
}
