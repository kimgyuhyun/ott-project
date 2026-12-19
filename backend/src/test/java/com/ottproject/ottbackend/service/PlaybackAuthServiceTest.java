package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

import com.ottproject.ottbackend.dto.EpisodeDto;
import com.ottproject.ottbackend.mybatis.EpisodeMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PlaybackAuthServiceTest {
    @Mock
    private EpisodeMapper episodes;

    @Mock
    private MembershipEligibilityService membership;

    @InjectMocks
    private PlaybackAuthService playback;

    @Test
    void 같은_화라도_발급할_때마다_로그인과_멤버십을_다시_확인한다() {
        given(episodes.findEpisodeById(4L))
                .willReturn(EpisodeDto.builder().episodeNumber(4).build());
        given(membership.isMember(1L)).willReturn(true, false);

        assertThat(playback.canStream(1L, 4L)).isTrue();
        assertThat(playback.canStream(null, 4L)).isFalse();
        assertThat(playback.canStream(1L, 4L)).isFalse();
    }

    @Test
    void 무료_화도_로그인이_필요하지만_멤버십은_필요하지_않다() {
        given(episodes.findEpisodeById(3L))
                .willReturn(EpisodeDto.builder().episodeNumber(3).build());

        assertThat(playback.canStream(null, 3L)).isFalse();
        assertThat(playback.canStream(1L, 3L)).isTrue();
        verifyNoInteractions(membership);
    }
}
