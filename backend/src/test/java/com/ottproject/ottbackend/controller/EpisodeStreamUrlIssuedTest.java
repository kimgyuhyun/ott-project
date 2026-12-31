package com.ottproject.ottbackend.controller;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ottproject.ottbackend.service.PaidPlaybackService;
import com.ottproject.ottbackend.service.PlaybackSlotService;
import com.ottproject.ottbackend.service.PlayerService;
import com.ottproject.ottbackend.util.SecurityUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 스트림 URL 발급이 GET 과 POST 에서 같은 응답을 주고 같은 상태를 남기는지 확인한다. */
class EpisodeStreamUrlIssuedTest {

    private final PlayerService player = mock(PlayerService.class);
    private final SecurityUtil security = mock(SecurityUtil.class);
    private final PlaybackSlotService slots = mock(PlaybackSlotService.class);
    private final PaidPlaybackService paidPlayback = mock(PaidPlaybackService.class);
    private final MockHttpSession session = new MockHttpSession();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
                    new EpisodeController(player, security, slots, paidPlayback))
            .build();

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"GET", "POST"})
    @DisplayName("발급하면 쿼리의 playbackId 로 시청 자리를 잡고 유료 재생을 기록한다")
    void issuesUrlAndRecordsState(String method) throws Exception {
        given(security.getCurrentUserIdOrNull(session)).willReturn(1L);
        given(player.canStream(1L, 4L)).willReturn(true);
        given(player.getStreamUrl(1L, 4L)).willReturn("https://example.invalid/master.m3u8");

        mvc.perform(request(HttpMethod.valueOf(method), "/api/episodes/4/stream-url?playbackId=tab-1")
                        .session(session))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.url").value("https://example.invalid/master.m3u8"));

        verify(slots).acquire(1L, session.getId(), "tab-1");
        verify(paidPlayback).record(1L, 4L);
    }
}
