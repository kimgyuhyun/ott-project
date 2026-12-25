"use client";
import { useState, useEffect, useRef, Suspense } from "react";
import { useSearchParams } from "next/navigation";
import AnimeDetailModal from "@/components/anime/AnimeDetailModal";
import FilterSidebar from "@/components/search/FilterSidebar";
import AnimeGrid from "@/components/search/AnimeGrid";
import { searchContent } from "@/lib/api/search";
import {
  getGenres,
  getTags,
  getSeasons,
  getYearOptions,
  getStatuses,
  getTypes,
  listAnime,
} from "@/lib/api/anime";
import { AnimeListItem } from "@/types/anime";
import styles from "./TagsPage.module.css";

const PAGE_SIZE = 10;

/**
 * 년도 필터 값을 목록 API 의 조건으로 바꾼다.
 * 값은 서버의 년도 옵션이 주는 네 가지다: 2025-Q3, 2015, 2000s, before-2000
 */
const toYearParams = (value?: string) => {
  if (!value) return {};
  if (value.startsWith("before-"))
    return { yearTo: Number(value.slice("before-".length)) - 1 };
  if (value.endsWith("s")) {
    const from = parseInt(value);
    return { yearFrom: from, yearTo: from + 9 };
  }
  const [year, quarter] = value.split("-Q");
  return { year: Number(year), quarter: quarter ? Number(quarter) : null };
};

/**
 * 태그별 검색 페이지
 * 2단 레이아웃: 좌측 필터 사이드바 + 우측 애니메이션 그리드
 */
function TagsPageContent() {
  console.log("[DEBUG] TagsPage 컴포넌트 렌더링");
  const searchParams = useSearchParams();
  const [isModalOpen, setIsModalOpen] = useState(false);
  const [selectedAnime, setSelectedAnime] = useState<AnimeListItem | null>(
    null,
  );
  const [animes, setAnimes] = useState<AnimeListItem[]>([]);
  const [total, setTotal] = useState(0);
  const [isLoading, setIsLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [loadMoreFailed, setLoadMoreFailed] = useState(false);
  const searchSeqRef = useRef(0); // 조건을 바꾸기 전에 보낸 요청의 응답을 버린다

  // 무한스크롤링을 위한 상태
  const [currentPage, setCurrentPage] = useState(0);
  const [hasMore, setHasMore] = useState(true);
  const [isLoadingMore, setIsLoadingMore] = useState(false);
  const [cursorId, setCursorId] = useState<number | null>(null);
  const [cursorRating, setCursorRating] = useState<number | null>(null);

  // 필터 상태
  const [filters, setFilters] = useState({
    watchable: true,
    membership: false,
  });

  const [selectedGenreIds, setSelectedGenreIds] = useState<number[]>([]);
  const [selectedTagIds, setSelectedTagIds] = useState<number[]>([]);
  const [selectedSeasons, setSelectedSeasons] = useState<string[]>([]);
  const [selectedStatuses, setSelectedStatuses] = useState<string[]>([]);
  const [selectedTypes, setSelectedTypes] = useState<string[]>([]);
  const urlSearch = searchParams.get("search") ?? "";
  const [searchQuery, setSearchQuery] = useState(urlSearch);
  const [sortBy, setSortBy] = useState<string>("popular");
  const [selectedYear, setSelectedYear] = useState<number | null>(null);
  const [selectedStatus, setSelectedStatus] = useState<string | null>(null);
  const [selectedType, setSelectedType] = useState<string | null>(null);
  const [genreOptions, setGenreOptions] = useState<
    { id: number; name: string; color?: string }[]
  >([]);
  const [tagOptions, setTagOptions] = useState<
    { id: number; name: string; color?: string }[]
  >([]);
  const [seasonOptions, setSeasonOptions] = useState<string[]>([]);
  const [yearOptions, setYearOptions] = useState<
    { value: string; label: string; type: string }[]
  >([]);
  const [statusOptions, setStatusOptions] = useState<
    { key: string; label: string }[]
  >([]);
  const [typeOptions, setTypeOptions] = useState<
    { key: string; label: string }[]
  >([]);

  useEffect(() => {
    setSearchQuery(urlSearch);
  }, [urlSearch]);

  // 필터 옵션 로드. 목록은 아래의 executeSearch 만 읽는다.
  useEffect(() => {
    (async () => {
      try {
        const [gs, ts, ss, yos, sts, tps] = await Promise.all([
          getGenres(),
          getTags(),
          getSeasons(),
          getYearOptions(),
          getStatuses(),
          getTypes(),
        ]);

        // API 응답 로그
        console.log("필터 옵션 로딩 완료:", {
          genres: Array.isArray(gs) ? gs.length : 0,
          tags: Array.isArray(ts) ? ts.length : 0,
          seasons: Array.isArray(ss) ? ss.length : 0,
          yearOptions: Array.isArray(yos) ? yos.length : 0,
          statuses: Array.isArray(sts) ? sts.length : 0,
          types: Array.isArray(tps) ? tps.length : 0,
        });

        // 장르/태그 데이터 구조 확인
        console.log("장르 데이터 샘플:", Array.isArray(gs) ? gs[0] : null);
        console.log("태그 데이터 샘플:", Array.isArray(ts) ? ts[0] : null);

        setGenreOptions(Array.isArray(gs) ? gs : []);
        setTagOptions(Array.isArray(ts) ? ts : []);
        setSeasonOptions(Array.isArray(ss) ? ss : []);
        setYearOptions(Array.isArray(yos) ? yos : []);
        setStatusOptions(Array.isArray(sts) ? sts : []);
        setTypeOptions(Array.isArray(tps) ? tps : []);
      } catch (e) {
        console.error("필터 옵션 로드 실패", e);
      }
    })();
  }, []);

  // 검색어나 필터가 바뀌면 자동 검색 실행
  useEffect(() => {
    console.log("[DEBUG] 필터 변경 감지:", {
      selectedSeasons,
      selectedStatuses,
      selectedTypes,
      selectedGenreIds,
      selectedTagIds,
    });
    // 필터가 있으면 필터링된 결과, 없으면 초기 목록
    executeSearch();
  }, [
    selectedSeasons,
    selectedStatuses,
    selectedTypes,
    selectedGenreIds,
    selectedTagIds,
    selectedYear,
    selectedStatus,
    selectedType,
    filters,
    sortBy,
    searchQuery,
  ]);

  // 애니메이션 검색 실행
  const executeSearch = async (isLoadMore: boolean = false) => {
    const seq = isLoadMore ? searchSeqRef.current : ++searchSeqRef.current;
    setLoadMoreFailed(false);
    try {
      if (isLoadMore) {
        setIsLoadingMore(true);
      } else {
        setIsLoading(true);
        setIsLoadingMore(false); // 버려진 더 불러오기는 이 값을 끄지 않는다
        setCurrentPage(0); // 새 검색 시 페이지 초기화
      }
      setError(null);

      const normalizeToArray = (data: unknown): AnimeListItem[] => {
        const isArr = Array.isArray(data);
        const hasContent =
          data && Array.isArray((data as { content: unknown[] }).content);
        const hasItems =
          data && Array.isArray((data as { items: unknown[] }).items);
        console.log(
          "[검색응답] typeof=",
          typeof data,
          "isArray=",
          isArr,
          "keys=",
          data ? Object.keys(data) : null,
        );
        if (isArr) return data as AnimeListItem[];
        if (hasContent) return (data as { content: AnimeListItem[] }).content;
        if (hasItems) return (data as { items: AnimeListItem[] }).items;
        console.warn("[검색응답] 예상치 못한 구조, 빈 배열로 처리:", data);
        return [];
      };

      let collected: AnimeListItem[] = [];
      let totalCount = 0;
      const page = isLoadMore ? currentPage + 1 : 0;

      // 정렬 값을 백엔드 API 형식으로 변환
      const getSortValue = (sort: string) => {
        switch (sort) {
          case "latest":
            return "id";
          case "popular":
            return "popular";
          case "rating":
            return "rating";
          default:
            return "id";
        }
      };

      // 목록 API 사용: 키워드가 있으면 searchContent, 없으면 listAnime
      if (searchQuery.trim()) {
        const raw = await searchContent(
          searchQuery.trim(),
          selectedGenreIds,
          selectedTagIds,
          getSortValue(sortBy),
          page,
          PAGE_SIZE,
        );
        collected = normalizeToArray(raw);
        totalCount = (raw as { total?: number }).total ?? 0;
      } else {
        console.log("[DEBUG] 필터 값들:", {
          selectedSeasons,
          selectedStatuses,
          selectedTypes,
          selectedYear,
          selectedStatus,
          selectedType,
        });
        console.log("[DEBUG] selectedSeasons 상세:", selectedSeasons);

        // listAnime 사용하여 모든 필터링을 백엔드에서 처리
        const list = await listAnime({
          genreIds: selectedGenreIds.length > 0 ? selectedGenreIds : null,
          tagIds: selectedTagIds.length > 0 ? selectedTagIds : null,
          year: selectedYear,
          ...toYearParams(selectedSeasons[0]),
          isExclusive: filters.membership ? true : null,
          status:
            selectedStatuses.length > 0 ? selectedStatuses[0] : selectedStatus,
          type: selectedTypes.length > 0 ? selectedTypes[0] : selectedType,
          sort: getSortValue(sortBy),
          page: page,
          size: PAGE_SIZE,
          cursorId: isLoadMore ? (cursorId ?? undefined) : undefined,
          cursorRating:
            isLoadMore && sortBy === "rating"
              ? (cursorRating ?? undefined)
              : undefined,
        });
        console.log("[DEBUG] listAnime 응답:", list);
        collected = list.items;
        totalCount = list.total;
        console.log("[DEBUG] 최종 collected:", collected);
      }

      if (seq !== searchSeqRef.current) return;

      let uniqueResults: AnimeListItem[] = [];
      if (Array.isArray(collected)) {
        uniqueResults = collected.filter((anime, index, self) => {
          const key = anime?.aniId;
          return index === self.findIndex((a) => a?.aniId === key);
        });
      } else {
        console.warn("[검색응답] 배열이 아님. 빈 배열로 처리:", collected);
        uniqueResults = [];
      }

      // 무한스크롤링 처리 + 커서 업데이트
      if (isLoadMore) {
        setAnimes((prev) => {
          const seen = new Set(prev.map((anime) => anime.aniId));
          return [
            ...prev,
            ...uniqueResults.filter((anime) => !seen.has(anime.aniId)),
          ];
        });
        setCurrentPage(page);
      } else {
        setAnimes(uniqueResults);
        setCurrentPage(0);
        setCursorId(null);
        setCursorRating(null);
      }

      // 다음 커서 계산
      if (uniqueResults.length > 0) {
        const last = uniqueResults[uniqueResults.length - 1];
        const lastId = last?.aniId;
        const lastRating = last?.rating;
        setCursorId(Number(lastId));
        setCursorRating(typeof lastRating === "number" ? lastRating : null);
      }

      setTotal(totalCount);
      setHasMore((page + 1) * PAGE_SIZE < totalCount);

      if (
        (searchQuery.trim() ||
          selectedGenreIds.length ||
          selectedTagIds.length) &&
        uniqueResults.length === 0
      ) {
        console.log("[검색] 결과 없음", {
          searchQuery,
          selectedGenreIds,
          selectedTagIds,
        });
      }
    } catch (err) {
      if (seq !== searchSeqRef.current) return;
      console.error("애니메이션 검색 실패:", err);
      if (isLoadMore) {
        setLoadMoreFailed(true); // 보던 목록은 그대로 둔다
      } else {
        setError("검색에 실패했습니다. 다시 시도해주세요.");
        setAnimes([]);
      }
    } finally {
      if (seq !== searchSeqRef.current) return;
      if (isLoadMore) {
        setIsLoadingMore(false);
      } else {
        setIsLoading(false);
      }
    }
  };

  // 검색어 변경 핸들러
  const handleSearch = (query: string) => {
    setSearchQuery(query);
    // 검색어는 useEffect에서 자동으로 처리되므로 여기서는 호출하지 않음
  };

  // 장르 선택/해제
  const toggleGenre = (genreId: number) => {
    setSelectedGenreIds((prev: number[]) =>
      prev.includes(genreId)
        ? prev.filter((g: number) => g !== genreId)
        : [...prev, genreId],
    );
  };

  // 태그 선택/해제
  const toggleTag = (tagId: number) => {
    setSelectedTagIds((prev: number[]) =>
      prev.includes(tagId)
        ? prev.filter((g: number) => g !== tagId)
        : [...prev, tagId],
    );
  };

  // 고급 필터 변경
  const handleFilterChange = (key: string, value: boolean) => {
    setFilters((prev: { watchable: boolean; membership: boolean }) => ({
      ...prev,
      [key]: value,
    }));
  };

  // 연도/상태 변경 (기존 단일 선택)
  const handleYearChange = (year: number | null) => setSelectedYear(year);
  const handleStatusChange = (status: string | null) =>
    setSelectedStatus(status);
  const handleTypeChange = (type: string | null) => setSelectedType(type);

  // 시즌/상태/타입 선택 핸들러. 서버가 하나씩만 받으므로 하나만 고른다
  const handleSeasonToggle = (season: string) => {
    setSelectedSeasons((prev: string[]) =>
      prev.includes(season) ? [] : [season],
    );
  };

  const handleStatusToggle = (status: string) => {
    setSelectedStatuses((prev: string[]) =>
      prev.includes(status) ? [] : [status],
    );
  };

  const handleTypeToggle = (type: string) => {
    setSelectedTypes((prev: string[]) => (prev.includes(type) ? [] : [type]));
  };

  // 필터 초기화
  const resetFilters = () => {
    setSelectedGenreIds([]);
    setSelectedTagIds([]);
    setSelectedSeasons([]);
    setSelectedStatuses([]);
    setSelectedTypes([]);
    setSearchQuery("");
    setSortBy("popular");
    setSelectedYear(null);
    setSelectedStatus(null);
    setSelectedType(null);
    setFilters({
      watchable: true,
      membership: false,
    });
    setAnimes([]);
    setCurrentPage(0);
    setHasMore(true);
  };

  // 스크롤 이벤트 감지하여 무한스크롤링 처리
  const handleScroll = () => {
    // 로딩 중이면 추가 호출 방지. 실패한 뒤에는 스크롤마다 되풀이하지 않고 "다시 시도" 를 기다린다
    if (isLoadingMore || !hasMore || isLoading || loadMoreFailed) return;

    const scrollTop = window.scrollY;
    const windowHeight = window.innerHeight;
    const documentHeight = document.documentElement.scrollHeight;

    // 페이지 하단에 거의 도달했을 때 (800px 여유로 조정)
    if (scrollTop + windowHeight >= documentHeight - 800) {
      // 디바운싱: 연속 호출 방지
      if (!isLoadingMore) {
        executeSearch(true); // 추가 로드
      }
    }
  };

  // 스크롤 이벤트 리스너 등록/해제 (디바운싱 적용)
  useEffect(() => {
    let timeoutId: number;

    const debouncedHandleScroll = () => {
      window.clearTimeout(timeoutId);
      timeoutId = window.setTimeout(handleScroll, 100); // 100ms 디바운싱
    };

    window.addEventListener("scroll", debouncedHandleScroll);
    return () => {
      window.removeEventListener("scroll", debouncedHandleScroll);
      window.clearTimeout(timeoutId);
    };
  }, [currentPage, hasMore, isLoadingMore, isLoading, loadMoreFailed]);

  // 애니메이션 클릭 핸들러
  const handleAnimeClick = (anime: AnimeListItem) => {
    setSelectedAnime(anime);
    setIsModalOpen(true);
  };

  return (
    <div className={styles.root}>
      <main>
        {/* 2단 레이아웃: 좌측 필터 + 우측 결과 */}
        <div className={styles.layoutContainer}>
          {/* 좌측 필터 사이드바 */}
          <FilterSidebar
            selectedGenreIds={selectedGenreIds}
            selectedTagIds={selectedTagIds}
            selectedSeasons={selectedSeasons}
            selectedStatuses={selectedStatuses}
            selectedTypes={selectedTypes}
            filters={filters}
            searchQuery={searchQuery}
            selectedYear={selectedYear}
            selectedStatus={selectedStatus}
            selectedType={selectedType}
            genreOptions={genreOptions}
            tagOptions={tagOptions}
            seasonOptions={seasonOptions}
            yearOptions={yearOptions}
            statusOptions={statusOptions}
            typeOptions={typeOptions}
            onGenreChange={toggleGenre}
            onTagChange={toggleTag}
            onSeasonChange={handleSeasonToggle}
            onStatusChange={handleStatusToggle}
            onTypeChange={handleTypeToggle}
            onFilterChange={handleFilterChange}
            onResetFilters={resetFilters}
          />

          {/* 우측 애니메이션 그리드 */}
          <AnimeGrid
            animes={animes}
            total={total}
            isLoading={isLoading}
            error={error}
            loadMoreFailed={loadMoreFailed}
            onRetryLoadMore={() => executeSearch(true)}
            searchQuery={searchQuery}
            selectedGenres={selectedGenreIds.map(
              (id: number) =>
                genreOptions.find(
                  (g: { id: number; name: string; color?: string }) =>
                    g.id === id,
                )?.name ?? String(id),
            )}
            selectedTags={selectedTagIds.map(
              (id: number) =>
                tagOptions.find(
                  (t: { id: number; name: string; color?: string }) =>
                    t.id === id,
                )?.name ?? String(id),
            )}
            selectedSeasons={selectedSeasons.map(
              (season: string) =>
                yearOptions.find(
                  (y: { value: string; label: string; type: string }) =>
                    y.value === season,
                )?.label ?? season,
            )}
            selectedStatuses={selectedStatuses}
            selectedTypes={selectedTypes}
            sortBy={sortBy}
            onSortChange={setSortBy}
            onAnimeClick={handleAnimeClick}
          />
        </div>
      </main>

      {/* 애니메이션 상세 모달 */}
      {isModalOpen && selectedAnime && (
        <AnimeDetailModal
          anime={selectedAnime}
          isOpen={isModalOpen}
          onClose={() => setIsModalOpen(false)}
        />
      )}
    </div>
  );
}

export default function TagsPage() {
  return (
    <Suspense
      fallback={
        <div className={styles.root}>
          <main>로딩 중...</main>
        </div>
      }
    >
      <TagsPageContent />
    </Suspense>
  );
}
