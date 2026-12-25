package com.ottproject.ottbackend.controller;

import com.ottproject.ottbackend.dto.AnimeDetailDto;
import com.ottproject.ottbackend.dto.AnimeListDto;
import com.ottproject.ottbackend.dto.PagedResponse;
import com.ottproject.ottbackend.enums.AnimeStatus;
import com.ottproject.ottbackend.exception.RedisUnavailable;
import com.ottproject.ottbackend.service.AnimeCacheService;
import com.ottproject.ottbackend.service.AnimeQueryService;
import com.ottproject.ottbackend.service.FavoriteAnimeService;
import com.ottproject.ottbackend.service.PersonalizedRecommendationService;
import com.ottproject.ottbackend.util.SecurityUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * AnimeController
 *
 * 큰 흐름
 * - 애니 목록/상세를 조회한다. 목록은 필터/정렬/페이지네이션을 지원한다.
 *
 * 엔드포인트 개요
 * - GET /api/anime: 목록 조회(필터/정렬/페이지)
 * - GET /api/anime/{aniId}: 상세 조회(로그인 시 isFavorited 포함)
 */
@Slf4j
@RequiredArgsConstructor
@RestController
@RequestMapping("/api/anime")
public class AnimeController {

    private final AnimeQueryService queryService;
    private final SecurityUtil securityUtil;
    private final PersonalizedRecommendationService personalizedRecommendationService;
    private final RedisTemplate<String, Object> redisTemplate;
    private final AnimeCacheService animeCacheService;
    private final FavoriteAnimeService favoriteAnimeService;

    /**
     * 애니 목록 조회(페이지네이션)
     */
    @Operation(summary = "애니 목록 조회", description = "필터/정렬/페이지네이션을 적용해 애니 목록을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping
    public PagedResponse<AnimeListDto> list(
            @RequestParam(required = false) AnimeStatus status,
            @RequestParam(required = false, name = "genreIds") List<Long> genreIds,
            @RequestParam(required = false) Double minRating,
            @RequestParam(required = false) Integer year,
            @RequestParam(required = false) Integer yearFrom,
            @RequestParam(required = false) Integer yearTo,
            @RequestParam(required = false) Integer quarter,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) Boolean isDub,
            @RequestParam(required = false) Boolean isSubtitle,
            @RequestParam(required = false) Boolean isExclusive,
            @RequestParam(required = false) Boolean isCompleted,
            @RequestParam(required = false) Boolean isNew,
            @RequestParam(required = false) Boolean isPopular,
            @RequestParam(defaultValue = "id") String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false, name = "tagIds") List<Long> tagIds) {

        return queryService.list(
                status,
                genreIds,
                minRating,
                year,
                yearFrom,
                yearTo,
                quarter,
                type,
                isDub,
                isSubtitle,
                isExclusive,
                isCompleted,
                isNew,
                isPopular,
                sort,
                page,
                size,
                tagIds);
    }

    /**
     * 애니 상세 조회
     */
    @Operation(summary = "애니 상세 조회", description = "에피소드/장르/제작사 포함 단건 상세 정보를 반환합니다. 로그인 시 isFavorited 포함")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @ApiResponse(responseCode = "404", description = "없거나 숨긴 작품")
    @GetMapping("/{aniId}")
    public AnimeDetailDto detail(
            @Parameter(description = "애니 ID", required = true) @PathVariable Long aniId, HttpServletRequest request) {
        Long userId = securityUtil.getCurrentUserIdOrNull(request.getSession(false)); // 비로그인이면 세션을 만들지 않는다
        AnimeDetailDto dto = animeCacheService.getDetailPublic(aniId); // 공용부는 캐시에서
        if (dto == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "작품을 찾을 수 없습니다."); // 없거나 숨긴 작품
        dto.setIsFavorited(favoriteAnimeService.isFavorited(aniId, userId)); // 찜여부는 요청마다 합성(비로그인은 false)
        return dto;
    }

    /**
     * 추천 애니메이션 조회 (개인화)
     */
    @Operation(summary = "개인화 추천 애니메이션 조회", description = "사용자 찜/시청/평점 기반 개인화 추천 애니메이션 목록을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/recommended")
    public List<AnimeListDto> getRecommended(@RequestParam(defaultValue = "6") int size) {
        Long userId = securityUtil.getCurrentUserIdOrNull(null);

        if (userId != null) {
            return personalizedRecommendationService.getPersonalizedRecommendations(userId, size);
        } else {
            return queryService
                    .list(
                            null, // status
                            null, // genreIds
                            null, // minRating
                            null, // year
                            null, // yearFrom
                            null, // yearTo
                            null, // quarter
                            null, // type
                            null, // isDub
                            null, // isSubtitle
                            null, // isExclusive
                            null, // isCompleted
                            null, // isNew
                            true, // isPopular
                            "rating", // sort
                            0, // page
                            size, // size
                            null // tagIds
                            )
                    .getItems();
        }
    }

    /**
     * 인기 애니메이션 조회
     */
    @Operation(summary = "인기 애니메이션 조회", description = "평점과 조회수를 기준으로 인기 애니메이션 목록을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/popular")
    public List<AnimeListDto> getPopular() {
        return animeCacheService.getPopular();
    }

    /**
     * 실시간 트렌딩(24h) 상위 작품 조회
     */
    @Operation(summary = "실시간 트렌딩(24h)", description = "최근 24시간 누적 활동 기반 상위 작품을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/trending-24h")
    public List<AnimeListDto> getTrending24h(@RequestParam(defaultValue = "10") int limit) {
        ZSetOperations<String, Object> zset = redisTemplate.opsForZSet();
        // 상한 강제. limit 이 Redis ZSet 범위의 끝 인덱스로 그대로 들어간다
        int safeLimit = com.ottproject.ottbackend.util.PageLimitUtil.clampSize(limit);
        java.util.Set<ZSetOperations.TypedTuple<Object>> tuples;
        try {
            tuples = zset.reverseRangeWithScores("trend:24h", 0, Math.max(0, safeLimit - 1));
        } catch (DataAccessException ex) {
            if (!RedisUnavailable.isUnavailable(ex)) {
                throw ex;
            }
            log.error("Redis 장애로 실시간 트렌딩을 조회할 수 없습니다.", ex);
            return List.of();
        }
        if (tuples == null || tuples.isEmpty()) {
            return List.of();
        }
        List<Long> ids = tuples.stream()
                .filter(t -> t.getValue() != null)
                .map(t -> t.getValue().toString())
                .filter(s -> {
                    try {
                        Long.parseLong(s);
                        return true;
                    } catch (Exception e) {
                        return false;
                    }
                })
                .map(Long::valueOf)
                .toList();
        return queryService.listByIds(ids);
    }

    /**
     * 요일별 신작 조회
     */
    @Operation(summary = "요일별 신작 조회", description = "broadcast_day 기준으로 요일별 애니 목록을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/weekly/{day}")
    public List<AnimeListDto> getWeeklyByDay(
            @Parameter(description = "요일 (monday..sunday)", required = true) @PathVariable String day,
            @RequestParam(defaultValue = "50") int limit) {
        return queryService.getWeeklyByDay(day, limit);
    }

    /**
     * 전체 장르/태그 마스터 목록 반환
     */
    @Operation(summary = "장르 목록", description = "활성 장르 전체를 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/genres")
    public List<com.ottproject.ottbackend.dto.GenreSimpleDto> getGenres() {
        return animeCacheService.getGenres();
    }

    @Operation(summary = "태그 목록", description = "전체 태그를 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/tags")
    public List<com.ottproject.ottbackend.dto.TagSimpleDto> getTags() {
        return queryService.getAllTags();
    }

    @Operation(summary = "시즌 목록", description = "애니메이션에 존재하는 시즌 목록을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/seasons")
    public List<String> getSeasons() {
        return queryService.getAllSeasons();
    }

    @Operation(summary = "년도/분기 옵션", description = "년도별 및 분기별 필터링 옵션을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/year-options")
    public List<com.ottproject.ottbackend.dto.YearOptionDto> getYearOptions() {
        return queryService.getYearOptions();
    }

    @Operation(summary = "상태 목록", description = "애니메이션 방영 상태 목록을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/statuses")
    public List<com.ottproject.ottbackend.dto.StatusOptionDto> getStatuses() {
        return queryService.getAllStatuses();
    }

    @Operation(summary = "타입 목록", description = "애니메이션 출시 타입 목록을 반환합니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @GetMapping("/types")
    public List<com.ottproject.ottbackend.dto.TypeOptionDto> getTypes() {
        return queryService.getAllTypes();
    }

    /**
     * 사용자 활동 기록 (개인화 추천용)
     */
    @Operation(summary = "사용자 활동 기록", description = "시청/찜/평점 활동을 기록하여 개인화 추천에 활용합니다.")
    @ApiResponse(responseCode = "200", description = "기록 성공")
    @PostMapping("/activity")
    public void recordActivity(@RequestParam Long animeId, @RequestParam String activityType) {
        Long userId = securityUtil.getCurrentUserIdOrNull(null);
        if (userId != null) {
            personalizedRecommendationService.recordUserActivity(userId, animeId, activityType);
        }
    }
}
