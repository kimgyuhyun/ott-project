package com.ottproject.ottbackend.controller;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ottproject.ottbackend.service.PaidPlaybackService;
import com.ottproject.ottbackend.service.PlaybackSlotService;
import com.ottproject.ottbackend.service.PlayerService;
import com.ottproject.ottbackend.util.SecurityUtil;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** 재생이 거절된 까닭을 상태 코드로 구분하는지 확인한다. 화면이 이 값으로 멤버십 안내를 띄울지 정한다. */
class EpisodeStreamUrlDeniedTest {

    private final PlayerService player = mock(PlayerService.class);
    private final SecurityUtil security = mock(SecurityUtil.class);
    private final MockHttpSession session = new MockHttpSession();
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new EpisodeController(
                    player, security, mock(PlaybackSlotService.class), mock(PaidPlaybackService.class)))
            .build();

    @ParameterizedTest(name = "볼 수 없는 회차 {0} → {1}")
    @CsvSource({"true, 404", "false, 403"})
    @DisplayName("볼 수 없는 회차는 404, 멤버십이 필요한 회차는 403으로 거절한다")
    void separatesUnavailableFromMembership(boolean unavailable, int expected) throws Exception {
        given(security.getCurrentUserIdOrNull(session)).willReturn(1L);
        given(player.isUnavailable(4L)).willReturn(unavailable);

        mvc.perform(get("/api/episodes/4/stream-url").session(session)).andExpect(status().is(expected));
    }

    @Test
    @DisplayName("로그인하지 않으면 볼 수 없는 회차여도 로그인 안내(403)가 먼저다")
    void anonymousIsAskedToLogin() throws Exception {
        given(security.getCurrentUserIdOrNull(session)).willReturn(null);
        given(player.isUnavailable(4L)).willReturn(true);

        mvc.perform(get("/api/episodes/4/stream-url").session(session)).andExpect(status().isForbidden());
    }
}
