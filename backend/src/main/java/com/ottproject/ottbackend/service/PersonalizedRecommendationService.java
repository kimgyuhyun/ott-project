package com.ottproject.ottbackend.service;

import com.ottproject.ottbackend.dto.AnimeListDto;
import com.ottproject.ottbackend.mybatis.AnimeQueryMapper;
import java.time.Clock;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

/**
 * 개인화 추천 서비스
 *
 * 큰 흐름
 * - 사용자 찜/시청진도/평점 기반으로 태그 가중치 계산
 * - Redis에 태그 선호도 캐싱
 * - 가중치 기반으로 개인화 추천 목록 생성
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PersonalizedRecommendationService {

    private final RedisTemplate<String, Object> redisTemplate;
    private final AnimeQueryMapper animeQueryMapper;
    private final AnimeQueryService animeQueryService;
    private final Clock clock;

    // Redis 키 패턴
    private static final String USER_FAVORITE_TAGS = "u:%d:favorite_tags";
    private static final String USER_WATCHED_ANIME = "u:%d:watched";
    private static final String USER_LIKED_TAGS = "u:%d:liked_tags";
    private static final String USER_RECOMMENDATIONS = "u:%d:recommendations";
    private static final String TREND_HOUR = "trend:hour:%d"; // 1시간 단위 집계. 24시간 순위는 읽을 때 합산한다

    /**
     * 사용자 개인화 추천 목록 조회
     */
    public List<AnimeListDto> getPersonalizedRecommendations(Long userId, int size) {
        // 상한 강제. 아래의 조회들이 이 값을 LIMIT 으로 쓴다
        size = com.ottproject.ottbackend.util.PageLimitUtil.clampSize(size);
        try {
            // 1. Redis에서 캐시된 추천 확인
            String cacheKey = String.format(USER_RECOMMENDATIONS, userId);
            String sizeField = String.valueOf(size); // 6개를 받아 간 뒤 20개를 요청해도 6개로 잘리지 않게 개수별로 둔다
            Object cachedIds = redisTemplate.opsForHash().get(cacheKey, sizeField);

            if (cachedIds != null) {
                log.debug("Redis 캐시에서 추천 목록 반환: userId={}, size={}", userId, size);
                // 카드가 아니라 번호만 캐시하고 다시 읽는다. 캐시된 뒤에 숨긴 작품이 나오지 않는다.
                return animeQueryService.listByIds(
                        Stream.of(cachedIds.toString().split(","))
                                .map(Long::valueOf)
                                .toList());
            }

            // 2. 개인화 추천 생성
            List<AnimeListDto> recommendations = generatePersonalizedRecommendations(userId, size);

            // 3. Redis에 캐시 (30분)
            if (!recommendations.isEmpty()) {
                String ids = recommendations.stream()
                        .map(anime -> anime.getAniId().toString())
                        .collect(Collectors.joining(","));
                redisTemplate.opsForHash().put(cacheKey, sizeField, ids);
                redisTemplate.expire(cacheKey, 30, TimeUnit.MINUTES);
            }

            log.info("개인화 추천 생성 완료: userId={}, size={}", userId, recommendations.size());
            return recommendations;

        } catch (Exception e) {
            log.error("개인화 추천 생성 실패: userId={}", userId, e);
            // 실패 시 기본 추천 (인기작)
            return getFallbackRecommendations(size, Set.of());
        }
    }

    /**
     * 개인화 추천 생성 로직
     */
    private List<AnimeListDto> generatePersonalizedRecommendations(Long userId, int size) {
        // 1. 사용자 태그 선호도 계산
        Set<Long> watchedAnime = getWatchedAnimeIds(userId);
        Map<Long, Double> tagWeights = calculateUserTagWeights(userId, watchedAnime);

        if (tagWeights.isEmpty()) {
            log.debug("사용자 태그 선호도 없음, 기본 추천 반환: userId={}", userId);
            return getFallbackRecommendations(size, watchedAnime);
        }

        // 2. 상위 태그 3개 선택
        List<Long> topTags = tagWeights.entrySet().stream()
                .sorted(Map.Entry.<Long, Double>comparingByValue().reversed())
                .limit(3)
                .map(Map.Entry::getKey)
                .toList();

        // 3. 태그 기반 애니메이션 조회. 시청한 작품이 모두 걸려도 후보가 남도록 그 수만큼 더 읽는다
        int candidateSize = Math.max(size, Math.min(size * 2, 20)); // 후보마다 점수를 매기므로 적게 둔다
        List<AnimeListDto> candidates = animeQueryMapper.findAniList(
                null, // status
                null, // genreIds
                null, // genreCount
                topTags, // tagIds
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
                null, // isPopular
                "rating", // sort
                candidateSize + watchedAnime.size(), // limit
                0, // offset
                null, // cursorId
                null, // cursorRating
                null // cursorIsPopular
                );

        // 4. 시청한 작품 제외 및 태그 가중치로 정렬. 점수 계산이 DB 를 조회하므로 작품마다 한 번만 구한다
        List<AnimeListDto> unwatched = candidates.stream()
                .filter(anime -> !watchedAnime.contains(anime.getAniId()))
                .limit(candidateSize)
                .toList();
        if (unwatched.isEmpty()) {
            return getFallbackRecommendations(size, watchedAnime);
        }
        Map<Long, Double> scores = unwatched.stream()
                .collect(Collectors.toMap(AnimeListDto::getAniId, anime -> calculateAnimeScore(anime, tagWeights)));
        return unwatched.stream()
                .sorted(Comparator.comparing((AnimeListDto anime) -> scores.get(anime.getAniId()))
                        .reversed())
                .limit(size)
                .toList();
    }

    /**
     * 사용자 태그 가중치 계산
     */
    private Map<Long, Double> calculateUserTagWeights(Long userId, Set<Long> watchedAnimeIds) {
        Map<Long, Double> tagWeights = new HashMap<>();

        try {
            // 1. 찜한 작품의 태그 가중치 (가중치: 3.0)
            addTagWeightsFromFavorites(userId, tagWeights, 3.0);

            // 2. 시청한 작품의 태그 가중치 (가중치: 2.0)
            addTagWeightsFromWatched(userId, watchedAnimeIds, tagWeights, 2.0);

            // 3. 높은 평점 준 작품의 태그 가중치 (가중치: 4.0)
            addTagWeightsFromHighRatings(userId, tagWeights, 4.0);

            // 4. Redis에 태그 가중치 캐시
            String redisKey = String.format(USER_FAVORITE_TAGS, userId);
            ZSetOperations<String, Object> zSetOps = redisTemplate.opsForZSet();

            // 기존 데이터 클리어
            redisTemplate.delete(redisKey);

            // 새 데이터 추가
            for (Map.Entry<Long, Double> entry : tagWeights.entrySet()) {
                zSetOps.add(redisKey, entry.getKey().toString(), entry.getValue());
            }

            // TTL 설정 (1시간)
            redisTemplate.expire(redisKey, 1, TimeUnit.HOURS);

        } catch (Exception e) {
            log.error("태그 가중치 계산 실패: userId={}", userId, e);
        }

        return tagWeights;
    }

    /**
     * 찜한 작품의 태그 가중치 추가
     */
    private void addTagWeightsFromFavorites(Long userId, Map<Long, Double> tagWeights, double weight) {
        try {
            // 찜한 작품의 태그 조회 (간단한 구현)
            List<Long> favoriteAnimeIds = animeQueryMapper.findFavoriteAnimeIds(userId);

            for (Long animeId : favoriteAnimeIds) {
                List<Long> tagIds = animeQueryMapper.findTagIdsByAnimeId(animeId);
                for (Long tagId : tagIds) {
                    tagWeights.merge(tagId, weight, Double::sum);
                }
            }
        } catch (Exception e) {
            log.warn("찜한 작품 태그 가중치 추가 실패: userId={}", userId, e);
        }
    }

    /**
     * 시청한 작품의 태그 가중치 추가
     */
    private void addTagWeightsFromWatched(
            Long userId, Set<Long> watchedAnimeIds, Map<Long, Double> tagWeights, double weight) {
        try {
            for (Long animeId : watchedAnimeIds) {
                List<Long> tagIds = animeQueryMapper.findTagIdsByAnimeId(animeId);
                for (Long tagId : tagIds) {
                    tagWeights.merge(tagId, weight, Double::sum);
                }
            }
        } catch (Exception e) {
            log.warn("시청한 작품 태그 가중치 추가 실패: userId={}", userId, e);
        }
    }

    /**
     * 높은 평점 작품의 태그 가중치 추가
     */
    private void addTagWeightsFromHighRatings(Long userId, Map<Long, Double> tagWeights, double weight) {
        try {
            // 4.0 이상 평점 준 작품들
            List<Long> highRatedAnimeIds = animeQueryMapper.findHighRatedAnimeIds(userId, 4.0);

            for (Long animeId : highRatedAnimeIds) {
                List<Long> tagIds = animeQueryMapper.findTagIdsByAnimeId(animeId);
                for (Long tagId : tagIds) {
                    tagWeights.merge(tagId, weight, Double::sum);
                }
            }
        } catch (Exception e) {
            log.warn("높은 평점 작품 태그 가중치 추가 실패: userId={}", userId, e);
        }
    }

    /**
     * 시청한 작품 ID 조회
     *
     * DB 의 진행률은 버퍼를 거쳐 늦게 반영되므로, 방금 재생한 작품은 Redis 집합에서 더한다.
     */
    private Set<Long> getWatchedAnimeIds(Long userId) {
        Set<Long> watchedAnimeIds = new HashSet<>();
        try {
            watchedAnimeIds.addAll(animeQueryMapper.findWatchedAnimeIds(userId));

            Set<Object> justWatched = redisTemplate.opsForSet().members(String.format(USER_WATCHED_ANIME, userId));
            if (justWatched != null) {
                justWatched.forEach(id -> watchedAnimeIds.add(Long.valueOf(id.toString())));
            }
        } catch (Exception e) {
            log.warn("시청한 작품 ID 조회 실패: userId={}", userId, e);
        }
        return watchedAnimeIds;
    }

    /**
     * 애니메이션 점수 계산 (태그 가중치 기반)
     */
    private double calculateAnimeScore(AnimeListDto anime, Map<Long, Double> tagWeights) {
        double rating = anime.getRating() == null ? 0.0 : anime.getRating(); // 아직 평점이 없는 작품은 null 이다
        try {
            List<Long> animeTagIds = animeQueryMapper.findTagIdsByAnimeId(anime.getAniId());

            double score = 0.0;
            for (Long tagId : animeTagIds) {
                score += tagWeights.getOrDefault(tagId, 0.0);
            }

            // 평점도 고려 (0.1 가중치)
            score += rating * 0.1;

            return score;
        } catch (Exception e) {
            log.warn("애니메이션 점수 계산 실패: animeId={}", anime.getAniId(), e);
            return rating; // 기본값: 평점
        }
    }

    /**
     * 기본 추천 (인기작, 시청한 작품 제외)
     */
    private List<AnimeListDto> getFallbackRecommendations(int size, Set<Long> watchedAnimeIds) {
        try {
            List<AnimeListDto> popular = animeQueryMapper.findAniList(
                    null, // status
                    null, // genreIds
                    null, // genreCount
                    null, // tagIds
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
                    size + watchedAnimeIds.size(), // limit
                    0, // offset
                    null, // cursorId
                    null, // cursorRating
                    null // cursorIsPopular
                    );
            return popular.stream()
                    .filter(anime -> !watchedAnimeIds.contains(anime.getAniId()))
                    .limit(size)
                    .toList();
        } catch (Exception e) {
            log.error("기본 추천 조회 실패", e);
            return Collections.emptyList();
        }
    }

    /**
     * 사용자 활동 기록 (시청/찜/평점)
     */
    public void recordUserActivity(Long userId, Long animeId, String activityType) {
        try {
            switch (activityType) {
                case "view" -> {
                    // 시청 기록
                    String watchedKey = String.format(USER_WATCHED_ANIME, userId);
                    redisTemplate.opsForSet().add(watchedKey, animeId.toString());
                    redisTemplate.expire(watchedKey, 1, TimeUnit.HOURS);

                    // 추천 캐시 무효화
                    String recKey = String.format(USER_RECOMMENDATIONS, userId);
                    redisTemplate.delete(recKey);
                }
                case "favorite" -> {
                    // 찜 기록
                    String favKey = String.format(USER_FAVORITE_TAGS, userId);
                    redisTemplate.delete(favKey); // 태그 가중치 재계산 필요

                    // 추천 캐시 무효화
                    String recKey = String.format(USER_RECOMMENDATIONS, userId);
                    redisTemplate.delete(recKey);
                }
                case "rating" -> {
                    // 평점 기록
                    String likedKey = String.format(USER_LIKED_TAGS, userId);
                    redisTemplate.delete(likedKey); // 태그 가중치 재계산 필요

                    // 추천 캐시 무효화
                    String recKey = String.format(USER_RECOMMENDATIONS, userId);
                    redisTemplate.delete(recKey);
                }
            }

            // 트렌드 카운팅
            String trendKey = trendKey(currentHour());
            redisTemplate.opsForZSet().incrementScore(trendKey, animeId.toString(), 1);
            redisTemplate.expire(trendKey, 25, TimeUnit.HOURS); // 순위에 쓰이는 24시간보다 한 시간 길게

        } catch (Exception e) {
            log.error("사용자 활동 기록 실패: userId={}, animeId={}, activity={}", userId, animeId, activityType, e);
        }
    }

    /**
     * 최근 24시간 활동이 많은 작품 ID (많은 순)
     */
    public List<Long> getTrendingAnimeIds(int limit) {
        long hour = currentHour();
        List<String> earlierKeys = LongStream.rangeClosed(1, 23)
                .mapToObj(ago -> trendKey(hour - ago))
                .toList();
        Set<ZSetOperations.TypedTuple<Object>> totals =
                redisTemplate.opsForZSet().unionWithScores(trendKey(hour), earlierKeys);
        if (totals == null) {
            return List.of();
        }
        return totals.stream()
                .sorted(Comparator.comparing((ZSetOperations.TypedTuple<Object> total) -> total.getScore())
                        .reversed())
                .limit(Math.max(1, limit))
                .map(total -> Long.valueOf(total.getValue().toString()))
                .toList();
    }

    private String trendKey(long hour) {
        return String.format(TREND_HOUR, hour);
    }

    /** 1970년부터 센 시간 수 */
    private long currentHour() {
        return Duration.ofMillis(clock.millis()).toHours();
    }
}
