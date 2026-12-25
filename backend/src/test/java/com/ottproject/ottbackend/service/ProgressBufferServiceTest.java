package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willReturn;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.ottproject.ottbackend.dto.EpisodeProgressFlushDto;
import com.ottproject.ottbackend.mybatis.PlayerProgressQueryMapper;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * ProgressBufferService 검증
 *
 * 왜 이 테스트가 필요한가
 * - 버퍼 값 형식("위치:길이:기록시각")은 쓰기와 flush 가 암묵적으로 공유하는 계약이다. 깨지면 진행률이 통째로 유실된다.
 * - flush 는 버퍼를 rename 으로 들어낸다. 이 순서가 무너지면 반영 중에 들어온 쓰기가 사라진다.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ProgressBufferServiceTest {

    private static final String BUFFER_KEY = "ott:progress-buffer:v1";
    private static final String FLUSHING_KEY = "ott:progress-buffer:v1:flushing";

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private PlayerProgressQueryMapper progressQueryMapper;

    @Mock
    private HashOperations<String, Object, Object> hashOps;

    @InjectMocks
    private ProgressBufferService service;

    @BeforeEach
    void setUp() {
        doReturn(hashOps).when(redisTemplate).opsForHash();
    }

    @Test
    @DisplayName("쓰기는 Redis 해시에만 남기고 DB 를 건드리지 않는다")
    void writeGoesToRedisOnly() {
        service.write(1L, 10L, 500, 1400);

        ArgumentCaptor<Object> value = ArgumentCaptor.forClass(Object.class);
        verify(hashOps)
                .put(
                        org.mockito.ArgumentMatchers.eq(BUFFER_KEY),
                        org.mockito.ArgumentMatchers.eq("1:10"),
                        value.capture());
        assertThat(value.getValue().toString()).startsWith("500:1400:");
        verify(progressQueryMapper, never()).upsertProgressBatch(org.mockito.ArgumentMatchers.anyList());
    }

    @Test
    @DisplayName("버퍼가 비어 있으면 아무것도 하지 않는다")
    void flushSkipsWhenEmpty() {
        given(redisTemplate.hasKey(FLUSHING_KEY)).willReturn(false);
        given(redisTemplate.hasKey(BUFFER_KEY)).willReturn(false);

        service.flush();

        verify(progressQueryMapper, never()).upsertProgressBatch(org.mockito.ArgumentMatchers.anyList());
        verify(redisTemplate, never()).rename(BUFFER_KEY, FLUSHING_KEY);
    }

    @Test
    @DisplayName("버퍼를 rename 으로 들어낸 뒤 배치 반영하고 스냅샷만 지운다")
    void flushDrainsAndUpserts() {
        given(redisTemplate.hasKey(FLUSHING_KEY)).willReturn(false);
        given(redisTemplate.hasKey(BUFFER_KEY)).willReturn(true);
        given(hashOps.entries(FLUSHING_KEY)).willReturn(Map.of("1:10", "500:1400:1700000000000"));

        service.flush();

        verify(redisTemplate).rename(BUFFER_KEY, FLUSHING_KEY);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<EpisodeProgressFlushDto>> rows = ArgumentCaptor.forClass(List.class);
        verify(progressQueryMapper).upsertProgressBatch(rows.capture());
        EpisodeProgressFlushDto row = rows.getValue().get(0);
        assertThat(row.getUserId()).isEqualTo(1L);
        assertThat(row.getEpisodeId()).isEqualTo(10L);
        assertThat(row.getPositionSec()).isEqualTo(500);
        assertThat(row.getDurationSec()).isEqualTo(1400);
        assertThat(row.getUpdatedAt()).isNotNull();

        // 새로 들어온 쓰기가 담기는 BUFFER_KEY 는 건드리지 않는다
        verify(redisTemplate).delete(FLUSHING_KEY);
        verify(redisTemplate, never()).delete(BUFFER_KEY);
    }

    /**
     * 앞선 flush 가 DB 오류로 중단되면 스냅샷이 남는다. 다음 주기가 그것을 먼저 처리하지 않으면 그 구간이 영영 유실된다.
     */
    @Test
    @DisplayName("이전 flush 가 남긴 스냅샷이 있으면 rename 없이 그것부터 반영한다")
    void flushResumesLeftoverSnapshot() {
        given(redisTemplate.hasKey(FLUSHING_KEY)).willReturn(true);
        given(hashOps.entries(FLUSHING_KEY)).willReturn(Map.of("2:20", "10:100:1700000000000"));

        service.flush();

        verify(redisTemplate, never()).rename(BUFFER_KEY, FLUSHING_KEY);
        verify(progressQueryMapper).upsertProgressBatch(org.mockito.ArgumentMatchers.anyList());
    }

    /** DB 장애를 행 단위 재시도로 받으면 행마다 커넥션을 기다린 뒤 전부 버리고 스냅샷까지 지운다. */
    @Test
    @DisplayName("DB 장애면 한 번만 시도하고 스냅샷을 남긴다 - 다음 주기가 같은 스냅샷을 반영한다")
    void flushKeepsSnapshotWhenDatabaseIsDown() {
        given(redisTemplate.hasKey(FLUSHING_KEY)).willReturn(true);
        given(hashOps.entries(FLUSHING_KEY))
                .willReturn(Map.of("1:10", "500:1400:1700000000000", "2:20", "10:100:1700000000000"));
        willThrow(new DataAccessResourceFailureException("connection refused"))
                .given(progressQueryMapper)
                .upsertProgressBatch(anyList());

        service.flush();

        verify(progressQueryMapper, times(1)).upsertProgressBatch(anyList());
        verify(redisTemplate, never()).delete(FLUSHING_KEY);

        willReturn(2).given(progressQueryMapper).upsertProgressBatch(anyList()); // DB 복구
        service.flush();

        verify(progressQueryMapper, times(2)).upsertProgressBatch(argThat(rows -> rows.size() == 2));
        verify(redisTemplate).delete(FLUSHING_KEY);
    }

    @Test
    @DisplayName("행 단위 재시도 중에 DB 가 끊기면 남은 행을 버리지 않고 중단한다")
    void flushKeepsSnapshotWhenDatabaseGoesDownDuringRowRetry() {
        given(redisTemplate.hasKey(FLUSHING_KEY)).willReturn(true);
        given(hashOps.entries(FLUSHING_KEY))
                .willReturn(Map.of("1:10", "500:1400:1700000000000", "2:20", "10:100:1700000000000"));
        willThrow(new DataIntegrityViolationException("fk"), new DataAccessResourceFailureException("refused"))
                .given(progressQueryMapper)
                .upsertProgressBatch(anyList());

        service.flush();

        verify(progressQueryMapper, times(2)).upsertProgressBatch(anyList());
        verify(redisTemplate, never()).delete(FLUSHING_KEY);
    }

    @Test
    @DisplayName("외래 키를 위반한 행만 버리고 나머지는 반영한 뒤 스냅샷을 지운다")
    void flushDropsOnlyInvalidRow() {
        given(redisTemplate.hasKey(FLUSHING_KEY)).willReturn(true);
        given(hashOps.entries(FLUSHING_KEY))
                .willReturn(Map.of("1:10", "500:1400:1700000000000", "2:20", "10:100:1700000000000"));
        willThrow(new DataIntegrityViolationException("fk"))
                .given(progressQueryMapper)
                .upsertProgressBatch(argThat(rows -> rows != null
                        && rows.stream().anyMatch(r -> r.getUserId().equals(2L))));

        service.flush();

        verify(progressQueryMapper)
                .upsertProgressBatch(argThat(
                        rows -> rows.size() == 1 && rows.get(0).getUserId().equals(1L)));
        verify(redisTemplate).delete(FLUSHING_KEY);
    }

    @Test
    @DisplayName("지정한 회차만 바로 반영하고 버퍼는 비우지 않는다")
    void persistWritesBufferedValueOfGivenEpisodes() {
        given(hashOps.multiGet(FLUSHING_KEY, List.of("1:10", "1:11"))).willReturn(Arrays.asList(null, null));
        given(hashOps.multiGet(BUFFER_KEY, List.of("1:10", "1:11")))
                .willReturn(Arrays.asList("500:1400:1700000000000", null));

        service.persist(1L, List.of(10L, 11L));

        verify(progressQueryMapper)
                .upsertProgressBatch(argThat(rows -> rows.size() == 1
                        && rows.get(0).getEpisodeId().equals(10L)
                        && rows.get(0).getPositionSec() == 500));
        verify(redisTemplate, never()).delete(BUFFER_KEY);
    }

    @Test
    @DisplayName("버퍼에 없으면 DB 를 부르지 않는다")
    void persistSkipsWhenNothingIsBuffered() {
        given(hashOps.multiGet(FLUSHING_KEY, List.of("1:10"))).willReturn(Arrays.asList((Object) null));
        given(hashOps.multiGet(BUFFER_KEY, List.of("1:10"))).willReturn(Arrays.asList((Object) null));

        service.persist(1L, List.of(10L));

        verify(progressQueryMapper, never()).upsertProgressBatch(anyList());
    }
}
