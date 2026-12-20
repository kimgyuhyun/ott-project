package com.ottproject.ottbackend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;

import com.ottproject.ottbackend.dto.EpisodeDto;
import com.ottproject.ottbackend.mybatis.EpisodeMapper;
import com.ottproject.ottbackend.util.HlsSignedUrlUtil;
import java.net.URI;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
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
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void 신규_마스터는_발급_한_시간_후_만료되며_경로와_만료값으로_서명한다() {
        given(episodes.findEpisodeById(4L))
                .willReturn(EpisodeDto.builder()
                        .videoUrl("https://media.invalid/show/master.m3u8")
                        .build());
        String key = UUID.randomUUID().toString();
        String previous = System.setProperty("secure.link.secret", key);
        try {
            long before = Instant.now().getEpochSecond();
            URI master = URI.create(playback.buildSignedStreamUrl(1L, 4L));
            long after = Instant.now().getEpochSecond();
            String[] params = master.getRawQuery().split("&");
            long expires = Long.parseLong(params[0].substring(2));

            assertThat(expires).isBetween(before + 3600, after + 3600);
            assertThat(params[0]).isEqualTo("e=" + expires);
            assertThat(params).hasSize(2);
            assertThat(master.getRawQuery()).doesNotContain("st=");
            assertThat(params[1])
                    .isEqualTo("sig=" + HlsSignedUrlUtil.generateSignature(master.getPath(), expires, key));
        } finally {
            if (previous == null) {
                System.clearProperty("secure.link.secret");
            } else {
                System.setProperty("secure.link.secret", previous);
            }
        }
    }

    @Test
    void 고정_서명_벡터가_Worker와_일치한다() {
        assertThat(HlsSignedUrlUtil.generateSignature("/show/master.m3u8", 1767229200L, "test-only-hls-key"))
                .isEqualTo("K19xVhfPtTQ-2k5BlPTeUgMfiC8zOs83a2lr6cVQXZw");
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
