package com.ottproject.ottbackend.service;

import com.ottproject.ottbackend.dto.EpisodeProgressResponseDto;
import com.ottproject.ottbackend.dto.RecentAnimeWatchDto;
import com.ottproject.ottbackend.dto.SkipMetaResponseDto;
import com.ottproject.ottbackend.dto.SubtitleDto;
import com.ottproject.ottbackend.entity.EpisodeProgress;
import com.ottproject.ottbackend.entity.EpisodeSkipMeta;
import com.ottproject.ottbackend.entity.SkipUsage;
import com.ottproject.ottbackend.entity.Subtitle;
import com.ottproject.ottbackend.enums.SkipType;
import com.ottproject.ottbackend.mybatis.EpisodeMapper;
import com.ottproject.ottbackend.mybatis.PlayerProgressQueryMapper;
import com.ottproject.ottbackend.repository.EpisodeProgressRepository;
import com.ottproject.ottbackend.repository.EpisodeRepository;
import com.ottproject.ottbackend.repository.EpisodeSkipMetaRepository;
import com.ottproject.ottbackend.repository.SkipUsageRepository;
import com.ottproject.ottbackend.repository.SubtitleRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * PlayerService
 *
 * 큰 흐름
 * - 플레이어 도메인의 모든 비즈니스 로직을 담당하는 서비스
 * - 자막, 스킵, 다음 에피소드, 스트림 URL, 진행률 등 플레이어 사용과 관련된 모든 기능 제공
 *
 * 메서드 개요
 * - 자막 관련: getSubtitlesByEpisode, getDefaultSubtitle, getSubtitleByLanguage
 * - 스킵 관련: getSkipMetaByEpisode, trackUsage
 * - 에피소드 관련: getNextEpisode, getStreamUrl, canStream
 * - 진행률 관련: saveProgress, getProgress, getBulkProgress
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PlayerService {
    private final SubtitleRepository subtitleRepository;
    private final EpisodeSkipMetaRepository skipMetaRepository;
    private final SkipUsageRepository skipUsageRepository;
    private final UserRepository userRepository;
    private final EpisodeRepository episodeRepository;
    private final EpisodeProgressRepository progressRepository;
    private final EpisodeMapper episodeMapper;
    private final PlayerProgressQueryMapper progressQueryMapper; // 진행률 쓰기는 전부 이 매퍼로 나간다
    private final com.ottproject.ottbackend.mybatis.PlayerQueryMapper playerQueryMapper;
    private final PlaybackAuthService playbackAuthService;
    private final ProgressBufferService progressBuffer;

    // === 자막 관련 기능 ===

    public List<SubtitleDto> getSubtitlesByEpisode(Long episodeId) {
        List<Subtitle> subtitles = subtitleRepository.findByEpisodeId(episodeId);
        return subtitles.stream().map(this::convertToSubtitleDto).collect(Collectors.toList());
    }

    public SubtitleDto getDefaultSubtitle(Long episodeId) {
        return subtitleRepository
                .findByEpisodeIdAndIsDefaultTrue(episodeId)
                .map(this::convertToSubtitleDto)
                .orElse(null);
    }

    public SubtitleDto getSubtitleByLanguage(Long episodeId, String language) {
        return subtitleRepository
                .findByEpisodeIdAndLanguage(episodeId, language)
                .map(this::convertToSubtitleDto)
                .orElse(null);
    }

    // === 스킵 관련 기능 ===

    public SkipMetaResponseDto getSkipMetaByEpisode(Long episodeId) {
        return skipMetaRepository
                .findByEpisodeId(episodeId)
                .map(this::convertToSkipMetaDto)
                .orElse(null);
    }

    /**
     * 스킵 사용 로깅
     */
    @Transactional
    public void trackUsage(Long userId, Long episodeId, SkipType type, Integer atSec) {
        var usage = SkipUsage.createSkipUsage(
                userId != null ? userRepository.findById(userId).orElse(null) : null,
                episodeRepository.findById(episodeId).orElseThrow(),
                type);
        usage.setSkipPosition(atSec);
        skipUsageRepository.save(usage);
    }

    /**
     * 스킵 사용 로깅 (문자열 타입)
     */
    @Transactional
    public void trackUsage(Long userId, Long episodeId, String type, Integer atSec) {
        SkipType t = null;
        if (type != null) {
            try {
                t = SkipType.valueOf(type.toUpperCase());
            } catch (IllegalArgumentException ignored) {
            }
        }
        if (t == null) return;
        trackUsage(userId, episodeId, t, atSec);
    }

    // === 에피소드 관련 기능 ===

    /**
     * 다음 에피소드 정보 조회
     * @param currentEpisodeId 현재 에피소드 ID
     * @return 다음 에피소드 정보 (없으면 null)
     */
    public com.ottproject.ottbackend.dto.EpisodeDto getNextEpisode(Long currentEpisodeId) {
        var current = episodeMapper.findEpisodeById(currentEpisodeId);
        if (current == null || current.getAnimeId() == null) {
            return null;
        }
        return episodeMapper.findNextEpisode(current.getAnimeId(), current.getEpisodeNumber());
    }

    /**
     * 사용자별 스트림 URL 생성
     * @param userId 사용자 ID
     * @param episodeId 에피소드 ID
     * @return 서명된 스트림 URL
     */
    public String getStreamUrl(Long userId, Long episodeId) {
        return playbackAuthService.buildSignedStreamUrl(userId, episodeId);
    }

    /**
     * 에피소드 재생 권한 검사
     * @param userId 사용자 ID
     * @param episodeId 에피소드 ID
     * @return 재생 가능 여부
     */
    public boolean canStream(Long userId, Long episodeId) {
        return playbackAuthService.canStream(userId, episodeId);
    }

    /** 멤버십과 관계없이 아무도 재생할 수 없는 회차인지(없음·비공개·숨긴 작품) */
    public boolean isUnavailable(Long episodeId) {
        return playbackAuthService.isUnavailable(episodeId);
    }

    // === 진행률 관련 기능 ===

    /**
     * 진행률 멱등 저장(있으면 갱신, 없으면 생성)
     *
     * - 위치·길이가 모두 유효하면 이전 값을 볼 필요가 없으므로 Redis 버퍼에만 쓰고 끝낸다(DB 접근 없음).
     *   실트래픽은 컨트롤러가 두 값을 모두 필수로 검증하므로 항상 이 경로를 탄다.
     * - 값이 불완전할 때만 이전 값과 병합해야 하므로 기존 DB 경로로 내려간다.
     *
     * 클래스 기본값이 readOnly 라 쓰기 메서드에는 @Transactional 을 다시 붙인다.
     * readOnly 트랜잭션은 커넥션까지 read-only 로 세팅되므로 아래 병합 upsert 가 DB 에서 거부된다.
     */
    @Transactional
    public void saveProgress(Long userId, Long episodeId, Integer positionSec, Integer durationSec) {
        if (positionSec != null && positionSec >= 0 && durationSec != null && durationSec > 0) {
            progressBuffer.write(userId, episodeId, Math.min(positionSec, durationSec), durationSec);
            return;
        }
        savePartialProgress(userId, episodeId, positionSec, durationSec);
    }

    /**
     * 위치·길이 중 하나가 비어 있을 때의 진행률 저장(이전 값과 병합해야 하므로 DB 경로)
     *
     * 왜 MyBatis 인가
     * - episode_progress 를 쓰는 경로는 한 수단만 쓴다(ARCHITECTURE 3). 버퍼 flush 가 같은 테이블을
     *   MyBatis 배치 upsert 로 반영하므로, 여기서 JPA 로 저장하면 한 테이블의 쓰기가 두 수단으로 갈린다.
     * - 병합을 SQL 한 문장에서 끝내므로 조회 후 저장 사이에 끼어든 갱신이 유실되지 않는다.
     * - 이 트랜잭션에는 JPA 쓰기가 없어 영속성 컨텍스트와 어긋날 여지도 없다.
     * - 없는 사용자·에피소드는 존재 확인 대신 외래 키가 거른다. 예외 종류만 바뀌고 응답은 종전과 같다
     *   (컨트롤러가 예외를 잡아 500 으로 답한다).
     */
    private void savePartialProgress(Long userId, Long episodeId, Integer positionSec, Integer durationSec) {
        progressQueryMapper.mergeProgress(
                userId,
                episodeId,
                (positionSec != null && positionSec >= 0) ? positionSec : null, // 음수는 무시 = 기존 위치 유지
                (durationSec != null && durationSec > 0) ? durationSec : null, // 0 이하는 무시 = 기존 길이 유지
                LocalDateTime.now());
    }

    /**
     * 진행률 단건 조회 - 아직 DB 에 반영되지 않은 버퍼 값을 먼저 본다
     */
    public java.util.Optional<EpisodeProgressResponseDto> getProgress(Long userId, Long episodeId) {
        var buffered = progressBuffer.read(userId, episodeId);
        if (buffered.isPresent()) return buffered;

        return progressRepository
                .findByUser_IdAndEpisode_Id(userId, episodeId)
                .map(p -> EpisodeProgressResponseDto.builder()
                        .positionSec(p.getPositionSec())
                        .durationSec(p.getDurationSec())
                        .updatedAt(p.getUpdatedAt())
                        .build());
    }

    /**
     * 진행률 벌크 조회(에피소드 ID 집합) - 아직 DB 에 반영되지 않은 버퍼 값으로 덮어쓴다
     */
    public Map<Long, EpisodeProgressResponseDto> getBulkProgress(Long userId, java.util.Collection<Long> episodeIds) {
        List<EpisodeProgress> list = progressRepository.findByUser_IdAndEpisode_IdIn(userId, episodeIds);
        Map<Long, EpisodeProgressResponseDto> map = new HashMap<>();

        for (EpisodeProgress p : list) {
            map.put(
                    p.getEpisode().getId(),
                    EpisodeProgressResponseDto.builder()
                            .positionSec(p.getPositionSec())
                            .durationSec(p.getDurationSec())
                            .updatedAt(p.getUpdatedAt())
                            .build());
        }
        map.putAll(progressBuffer.readAll(userId, episodeIds));
        return map;
    }

    /**
     * 사용자의 시청 기록 조회 (페이지네이션, 90일 제한)
     */
    public Map<String, Object> getWatchHistory(Long userId, int page, int size) {
        size = com.ottproject.ottbackend.util.PageLimitUtil.clampSize(size); // 상한 강제. 아래 PageRequest 가 이 값을 쓴다
        // 90일 전 날짜 계산
        LocalDateTime ninetyDaysAgo = LocalDateTime.now().minus(90, ChronoUnit.DAYS);

        // 사용자의 진행률이 있는 에피소드들을 조회 (90일 제한)
        var progressList = progressRepository.findByUser_IdAndUpdatedAtAfterOrderByUpdatedAtDesc(
                userId, ninetyDaysAgo, org.springframework.data.domain.PageRequest.of(page, size));

        // 결과 구성
        Map<String, Object> result = new HashMap<>();
        result.put(
                "content",
                progressList.getContent().stream()
                        .map(p -> Map.of(
                                "episodeId", p.getEpisode().getId(),
                                "animeId", p.getEpisode().getAnime().getId(),
                                "episodeNumber", p.getEpisode().getEpisodeNumber(),
                                "positionSec", p.getPositionSec(),
                                "durationSec", p.getDurationSec(),
                                "updatedAt", p.getUpdatedAt()))
                        .collect(Collectors.toList()));
        result.put("totalElements", progressList.getTotalElements());
        result.put("totalPages", progressList.getTotalPages());
        result.put("currentPage", page);
        result.put("size", size);

        return result;
    }

    /**
     * 애니별 최신 1건 시청 기록 (최신순)
     */
    public Map<String, Object> getRecentAnimeHistory(
            Long userId, int page, int size, java.time.LocalDateTime cursorUpdatedAt, Long cursorAnimeId) {
        size = com.ottproject.ottbackend.util.PageLimitUtil.clampSize(
                size); // 상한 강제. 매퍼 LIMIT·offset·응답 size 가 모두 이 값에서 나온다
        List<RecentAnimeWatchDto> items =
                playerQueryMapper.findRecentAnimeByUser(userId, size, page * size, cursorUpdatedAt, cursorAnimeId);
        Map<String, Object> result = new HashMap<>();
        result.put("items", items);
        result.put("currentPage", page);
        result.put("size", size);
        // total 계산은 별도 쿼리를 추가할 수 있으나, 우선 items 길이로 대응
        result.put("totalElements", items.size());
        result.put("totalPages", items.isEmpty() ? 0 : (page + 1));
        if (!items.isEmpty()) {
            RecentAnimeWatchDto last = items.get(items.size() - 1);
            result.put("nextCursorUpdatedAt", last.getUpdatedAt());
            result.put("nextCursorAnimeId", last.getAnimeId());
        }
        return result;
    }

    // === Private 변환 메서드들 ===

    private SubtitleDto convertToSubtitleDto(Subtitle subtitle) {
        return SubtitleDto.builder()
                .id(subtitle.getId())
                .episodeId(subtitle.getEpisode().getId())
                .language(subtitle.getLanguage())
                .url(subtitle.getUrl())
                .isDefault(subtitle.isDefault())
                .build();
    }

    private SkipMetaResponseDto convertToSkipMetaDto(EpisodeSkipMeta skipMeta) {
        return SkipMetaResponseDto.builder()
                .introStart(skipMeta.getIntroStart())
                .introEnd(skipMeta.getIntroEnd())
                .outroStart(skipMeta.getOutroStart())
                .outroEnd(skipMeta.getOutroEnd())
                .build();
    }
}
