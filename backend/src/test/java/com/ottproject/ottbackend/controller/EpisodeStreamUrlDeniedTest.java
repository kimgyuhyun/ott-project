package com.ottproject.ottbackend.controller;

import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ottproject.ottbackend.exception.ConcurrentStreamLimitException;
import com.ottproject.ottbackend.exception.GlobalExceptionHandler;
import com.ottproject.ottbackend.service.PaidPlaybackService;
import com.ottproject.ottbackend.service.PlaybackSlotService;
import com.ottproject.ottbackend.service.PlayerService;
import com.ottproject.ottbackend.util.SecurityUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 재생이 거절된 까닭을 상태 코드로 구분하는지 확인한다. 화면이 이 값으로 멤버십 안내를 띄울지 정한다. */
class EpisodeStreamUrlDeniedTest {

    private final PlayerService player = mock(PlayerService.class);
    private final SecurityUtil security = mock(SecurityUtil.class);
    private final MockHttpSession session = new MockHttpSession();
    private final PlaybackSlotService slots = mock(PlaybackSlotService.class);
    private final PaidPlaybackService paidPlayback = mock(PaidPlaybackService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
                    new EpisodeController(player, security, slots, paidPlayback))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @ParameterizedTest(name = "{0} 볼 수 없는 회차 {1} → {2}")
    @CsvSource({"GET, true, 404", "GET, false, 403", "POST, true, 404", "POST, false, 403"})
    @DisplayName("볼 수 없는 회차는 404, 멤버십이 필요한 회차는 403으로 거절한다")
    void separatesUnavailableFromMembership(String method, boolean unavailable, int expected) throws Exception {
        given(security.getCurrentUserIdOrNull(session)).willReturn(1L);
        given(player.isUnavailable(4L)).willReturn(unavailable);

        mvc.perform(request(HttpMethod.valueOf(method), "/api/episodes/4/stream-url")
                        .session(session))
                .andExpect(status().is(expected));
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"GET", "POST"})
    @DisplayName("로그인하지 않으면 볼 수 없는 회차여도 로그인 안내(403)가 먼저다")
    void anonymousIsAskedToLogin(String method) throws Exception {
        given(security.getCurrentUserIdOrNull(session)).willReturn(null);
        given(player.isUnavailable(4L)).willReturn(true);

        mvc.perform(request(HttpMethod.valueOf(method), "/api/episodes/4/stream-url")
                        .session(session))
                .andExpect(status().isForbidden());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"GET", "POST"})
    @DisplayName("동시 시청 한도를 넘으면 409로 거절하고 유료 재생 기록을 남기지 않는다")
    void concurrentLimitIsConflictWithoutRecord(String method) throws Exception {
        given(security.getCurrentUserIdOrNull(session)).willReturn(1L);
        given(player.canStream(1L, 4L)).willReturn(true);
        willThrow(new ConcurrentStreamLimitException(1)).given(slots).acquire(1L, session.getId(), null);

        mvc.perform(request(HttpMethod.valueOf(method), "/api/episodes/4/stream-url")
                        .session(session))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_STREAM_LIMIT"));

        verify(paidPlayback, never()).record(1L, 4L);
    }
}
