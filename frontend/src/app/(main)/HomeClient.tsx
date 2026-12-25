"use client";

import { useState, useEffect, useRef } from "react";
import WeeklySchedule from "@/components/home/WeeklySchedule";
import { getAnimeDetail } from "@/lib/api/anime";
import type { AnimeListItem } from "@/types/anime";
import AnimeDetailModal from "@/components/anime/AnimeDetailModal";
import { useAuth } from "@/lib/AuthContext";
import Image from "next/image";
import { api } from "@/lib/api/index";
import styles from "./page.module.css";

type OAuthUserInfoResponse = {
  authenticated: boolean;
  username?: string;
  authorities?: string[];
  principal?: string;
  oauth2User?: boolean;
  provider?: string;
  attributes?: Record<string, unknown>;
};

export interface Anime {
  id: number;
  title: string;
  posterUrl: string;
  rating: number | null;
  status: string;
  type: string;
  year: number;
  genres: string[];
  studios: string[];
  tags: string[];
  synopsis: string;
  fullSynopsis: string;
  episodeCount: number;
  duration: number;
  ageRating: string;
  createdAt: string;
  updatedAt: string;
  aniId?: number;
  titleEn?: string;
  titleJp?: string;
  isNew?: boolean;
}

type HomeClientProps = {
  initialAnimeList: Anime[];
  initialRecommendedAnime: Anime[];
  initialPopularAnime: Anime[];
  initialWeeklyAnime: Record<string, Anime[]>;
};

export default function HomeClient({
  initialAnimeList,
  initialRecommendedAnime,
  initialPopularAnime,
  initialWeeklyAnime,
}: HomeClientProps) {
  const [isModalOpen, setIsModalOpen] = useState(false);
  const [selectedAnime, setSelectedAnime] = useState<AnimeListItem | null>(
    null,
  );
  const [openReviewsTab, setOpenReviewsTab] = useState(false);
  const [animeList] = useState<Anime[]>(initialAnimeList);
  // 받은 사람의 번호를 함께 둔다. 로그아웃하거나 계정이 바뀌면 앞 사람의 추천을 쓰지 않는다.
  const [personalized, setPersonalized] = useState<{
    userId: string;
    items: Anime[];
  } | null>(null);
  const [popularAnime] = useState<Anime[]>(initialPopularAnime);
  const [weeklyAnime] = useState<Record<string, Anime[]>>(initialWeeklyAnime);
  const [currentBannerIndex, setCurrentBannerIndex] = useState(0);

  const bannerData = [
    {
      image: "/banners/Mainbanner1.png",
      badge: "신작",
      title: "새로운 애니메이션",
      subtitle: "지금 만나보세요",
      description: "최신 인기 작품들을 확인하세요",
    },
    {
      image: "/banners/Mainbanner2.png",
      badge: "인기작",
      title: "추천 애니메이션",
      subtitle: "놓치지 마세요",
      description: "많은 사람들이 사랑하는 작품들",
    },
  ];

  const { user, isAuthenticated, login } = useAuth();
  const userId = isAuthenticated ? user?.id : undefined;
  const recommendedAnime =
    userId && personalized?.userId === userId
      ? personalized.items
      : initialRecommendedAnime;
  const recommendedRef = useRef<HTMLDivElement | null>(null);
  const popularRef = useRef<HTMLDivElement | null>(null);
  const [recommendedScrollable, setRecommendedScrollable] = useState(false);
  const [popularScrollable, setPopularScrollable] = useState(false);

  const scrollByCard = (
    ref: React.RefObject<HTMLDivElement>,
    direction: number,
  ) => {
    const container = ref.current;
    if (!container) return;
    const firstItem = container.querySelector(
      `.${styles.carouselItem}`,
    ) as HTMLElement | null;
    const gapPx = 16;
    const scrollAmount = firstItem
      ? firstItem.getBoundingClientRect().width + gapPx
      : Math.max(240, container.clientWidth * 0.8);
    container.scrollBy({ left: direction * scrollAmount, behavior: "smooth" });
  };

  useEffect(() => {
    const timer = setInterval(() => {
      setCurrentBannerIndex((prev) => (prev + 1) % bannerData.length);
    }, 5000);
    return () => clearInterval(timer);
  }, [bannerData.length]);

  // 서버가 내려준 추천은 모두에게 같은 목록이다. 로그인한 사람은 자기 추천을 다시 받는다.
  useEffect(() => {
    if (!userId) return;
    let ignore = false;
    api
      .get<Anime[]>("/api/anime/recommended?size=20")
      .then((items) => {
        if (!ignore && items?.length) setPersonalized({ userId, items });
      })
      .catch(() => {
        // 못 받으면 서버가 내려준 추천을 그대로 보여 준다
      });
    return () => {
      ignore = true;
    };
  }, [userId]);

  useEffect(() => {
    const updateScrollability = () => {
      if (recommendedRef.current) {
        setRecommendedScrollable(
          recommendedRef.current.scrollWidth >
            recommendedRef.current.clientWidth + 4,
        );
      }
      if (popularRef.current) {
        setPopularScrollable(
          popularRef.current.scrollWidth > popularRef.current.clientWidth + 4,
        );
      }
    };

    updateScrollability();
    window.addEventListener("resize", updateScrollability);
    return () => window.removeEventListener("resize", updateScrollability);
  }, [recommendedAnime, popularAnime]);

  useEffect(() => {
    const setTheme = async () => {
      if (isAuthenticated && user) {
        try {
          const response = await fetch("/api/users/me/settings", {
            credentials: "include",
          });
          if (response.ok) {
            const contentType = response.headers.get("content-type");
            if (contentType && contentType.includes("application/json")) {
              const text = await response.text();
              if (text.trim()) {
                try {
                  const settings = JSON.parse(text);
                  if (
                    settings.theme &&
                    (settings.theme === "light" || settings.theme === "dark")
                  ) {
                    document.documentElement.setAttribute(
                      "data-theme",
                      settings.theme,
                    );
                  } else {
                    document.documentElement.setAttribute(
                      "data-theme",
                      "light",
                    );
                  }
                } catch {
                  document.documentElement.setAttribute("data-theme", "light");
                }
              } else {
                document.documentElement.setAttribute("data-theme", "light");
              }
            } else {
              document.documentElement.setAttribute("data-theme", "light");
            }
          } else {
            document.documentElement.setAttribute("data-theme", "light");
          }
        } catch {
          document.documentElement.setAttribute("data-theme", "light");
        }
      } else {
        document.documentElement.setAttribute("data-theme", "light");
      }
    };

    setTheme();
  }, [isAuthenticated, user]);

  useEffect(() => {
    const checkAuthStatus = async () => {
      if (isAuthenticated) return;

      try {
        try {
          const localResponse = await api.get("/api/users/me");
          if (localResponse) {
            const userData = {
              id: String(
                (localResponse as { id?: string | number }).id || "unknown",
              ),
              username: String(
                (localResponse as { username?: string }).username || "",
              ),
              email: String((localResponse as { email?: string }).email || ""),
              profileImage:
                typeof (localResponse as { profileImage?: string })
                  .profileImage === "string"
                  ? (localResponse as { profileImage?: string }).profileImage
                  : undefined,
            };
            login(userData);
            return;
          }
        } catch {
          // fallback to oauth status
        }

        const oauthResponse =
          await api.get<OAuthUserInfoResponse>("/oauth2/user-info");
        if (
          oauthResponse.authenticated &&
          (oauthResponse.attributes || oauthResponse.username)
        ) {
          const userData = {
            id: String(
              (oauthResponse as { id?: string }).id ||
                oauthResponse.attributes?.userId ||
                oauthResponse.attributes?.id ||
                "unknown",
            ),
            username: String(
              oauthResponse.username ||
                oauthResponse.attributes?.userName ||
                oauthResponse.attributes?.name ||
                "",
            ),
            email: String(
              (oauthResponse as { email?: string }).email ||
                oauthResponse.attributes?.userEmail ||
                oauthResponse.attributes?.email ||
                oauthResponse.username ||
                "",
            ),
            profileImage:
              typeof oauthResponse.attributes?.picture === "string"
                ? oauthResponse.attributes.picture
                : undefined,
          };
          login(userData);
        }
      } catch (error: unknown) {
        if (
          (error as Error & { response?: { status?: number } }).response
            ?.status !== 401
        ) {
          console.error("로그인 상태 확인 실패:", error);
        }
      }
    };

    checkAuthStatus();
  }, [isAuthenticated, login]);

  // 알림이 보내는 /?animeId=…&tab=reviews 로 들어오면 그 작품의 상세를 연다.
  // 읽은 뒤에는 주소에서 지워, 새로고침할 때 닫은 상세가 다시 열리지 않게 한다.
  useEffect(() => {
    const params = new URLSearchParams(window.location.search);
    const animeId = Number(params.get("animeId"));
    if (!animeId) return;
    window.history.replaceState(null, "", window.location.pathname);
    getAnimeDetail(animeId)
      .then((detail) => {
        setSelectedAnime(detail);
        setOpenReviewsTab(params.get("tab") === "reviews");
        setIsModalOpen(true);
      })
      .catch(() => alert("작품 정보를 불러올 수 없습니다."));
  }, []);

  const handleAnimeClick = async (
    anime:
      | Anime
      | {
          aniId?: number;
          id?: number;
          title?: string;
          titleEn?: string;
          titleJp?: string;
          posterUrl?: string;
          isNew?: boolean;
        },
  ) => {
    // 모달 오픈에 필요한 최소 정보(AnimeListItem)로 변환한다.
    const coerceToAnime = (
      src: Partial<AnimeListItem> & { id?: number },
    ): AnimeListItem => {
      const aniId = Number(src?.aniId ?? src?.id ?? 0);
      return {
        aniId,
        title: String(src?.title ?? src?.titleEn ?? src?.titleJp ?? ""),
        titleEn: src?.titleEn,
        titleJp: src?.titleJp,
        posterUrl: src?.posterUrl ?? "/placeholder-anime.jpg",
        rating: typeof src?.rating === "number" ? src.rating : 0,
        type: src?.type ? String(src.type) : undefined,
        year: Number(src?.year ?? new Date().getFullYear()),
        isNew: src?.isNew === true,
      };
    };

    try {
      const id = anime?.aniId ?? anime?.id;
      if (id) {
        const detail = await getAnimeDetail(id);
        setSelectedAnime(detail);
      } else {
        setSelectedAnime(coerceToAnime(anime));
      }
    } catch {
      setSelectedAnime(coerceToAnime(anime));
    } finally {
      setOpenReviewsTab(false);
      setIsModalOpen(true);
    }
  };

  return (
    <div className={styles.homeContainer}>
      <main className={styles.homeMain}>
        <div className={styles.mainBanner}>
          <div
            className={styles.bannerBackground}
            style={{
              backgroundImage: `url('${bannerData[currentBannerIndex].image}')`,
            }}
          />
          <div className={styles.bannerDots}>
            {bannerData.map((_, index) => (
              <div
                key={index}
                className={`${styles.bannerDot} ${index === currentBannerIndex ? styles.active : ""}`}
                onClick={() => setCurrentBannerIndex(index)}
              />
            ))}
          </div>
        </div>

        <section className={styles.contentSection}>
          <div className={styles.contentContainer}>
            <WeeklySchedule
              onAnimeClick={(anime) => handleAnimeClick(anime)}
              animeData={weeklyAnime}
            />
          </div>

          {recommendedAnime.length > 0 && (
            <div className={styles.contentContainer}>
              <h2 className={styles.sectionTitle}>추천 애니메이션</h2>
              <div className={styles.carouselWrapper}>
                {recommendedScrollable && (
                  <button
                    className={`${styles.carouselButton} ${styles.carouselButtonLeft}`}
                    aria-label="왼쪽으로"
                    onClick={() => scrollByCard(recommendedRef, -1)}
                  >
                    ‹
                  </button>
                )}
                <div className={styles.carouselViewport}>
                  <div className={styles.carouselTrack} ref={recommendedRef}>
                    {recommendedAnime.map((anime: Anime, idx: number) => (
                      <div
                        key={anime.aniId ?? anime.id ?? idx}
                        className={`${styles.animeGridItem} ${styles.carouselItem}`}
                        onClick={() => handleAnimeClick(anime)}
                      >
                        <Image
                          className={styles.animeGridPoster}
                          src={anime.posterUrl || "/placeholder-anime.jpg"}
                          alt={
                            anime.title ||
                            anime.titleEn ||
                            anime.titleJp ||
                            "애니메이션 포스터"
                          }
                          width={200}
                          height={280}
                        />
                        <div className={styles.animeGridTitle}>
                          {anime.title ||
                            anime.titleEn ||
                            anime.titleJp ||
                            "제목 없음"}
                        </div>
                      </div>
                    ))}
                  </div>
                </div>
                {recommendedScrollable && (
                  <button
                    className={`${styles.carouselButton} ${styles.carouselButtonRight}`}
                    aria-label="오른쪽으로"
                    onClick={() => scrollByCard(recommendedRef, 1)}
                  >
                    ›
                  </button>
                )}
              </div>
            </div>
          )}

          {popularAnime.length > 0 && (
            <div className={styles.contentContainer}>
              <h2 className={styles.sectionTitle}>인기 애니메이션</h2>
              <div className={styles.carouselWrapper}>
                {popularScrollable && (
                  <button
                    className={`${styles.carouselButton} ${styles.carouselButtonLeft}`}
                    aria-label="왼쪽으로"
                    onClick={() => scrollByCard(popularRef, -1)}
                  >
                    ‹
                  </button>
                )}
                <div className={styles.carouselViewport}>
                  <div className={styles.carouselTrack} ref={popularRef}>
                    {popularAnime.map((anime: Anime, idx: number) => (
                      <div
                        key={anime.aniId ?? anime.id ?? idx}
                        className={`${styles.animeGridItem} ${styles.carouselItem}`}
                        onClick={() => handleAnimeClick(anime)}
                      >
                        <Image
                          className={styles.animeGridPoster}
                          src={anime.posterUrl || "/placeholder-anime.jpg"}
                          alt={
                            anime.title ||
                            anime.titleEn ||
                            anime.titleJp ||
                            "애니메이션 포스터"
                          }
                          width={200}
                          height={280}
                        />
                        <div className={styles.animeGridTitle}>
                          {anime.title ||
                            anime.titleEn ||
                            anime.titleJp ||
                            "제목 없음"}
                        </div>
                      </div>
                    ))}
                  </div>
                </div>
                {popularScrollable && (
                  <button
                    className={`${styles.carouselButton} ${styles.carouselButtonRight}`}
                    aria-label="오른쪽으로"
                    onClick={() => scrollByCard(popularRef, 1)}
                  >
                    ›
                  </button>
                )}
              </div>
            </div>
          )}
        </section>
      </main>

      {isModalOpen && selectedAnime && (
        <AnimeDetailModal
          anime={selectedAnime}
          isOpen={isModalOpen}
          onClose={() => setIsModalOpen(false)}
          initialTab={openReviewsTab ? "reviews" : undefined}
        />
      )}
    </div>
  );
}
