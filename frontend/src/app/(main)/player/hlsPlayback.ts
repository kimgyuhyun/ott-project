import type Hls from "hls.js";
import type { ErrorData } from "hls.js";
import {
  concurrentStreamMessage,
  getEpisodeStreamUrl,
  PlayerApiError,
} from "@/lib/api/player";

function expired(url: string) {
  const e = Number(new URL(url, location.href).searchParams.get("e"));
  return e > 0 && e * 1000 < Date.now();
}

// XHR의 statusText는 Worker의 응답 본문이 아니다. 세그먼트는 바이너리로 받는다.
function expiredResponse(data: ErrorData, url: string) {
  const xhr = data.networkDetails;
  const body = xhr instanceof XMLHttpRequest ? xhr.response : null;
  const reason =
    body instanceof ArrayBuffer
      ? new TextDecoder().decode(body.slice(0, 64))
      : body;
  if (reason === "bad signature" || reason === "missing token") return false;
  return reason === "expired" || expired(url);
}

export function attachHls(
  video: HTMLVideoElement,
  episodeId: number,
  initialUrl: string,
  position: number,
  onLevels: (instance: Hls) => void,
  onRestoring: (value: boolean) => void,
  onError: (message: string, position: number) => void,
) {
  const lifetime = new AbortController();
  const { signal } = lifetime;
  let source: AbortController | undefined;
  let hls: Hls | undefined;
  let attempts = 0;
  let renewing = false;
  let timer: number | undefined;
  let playingFrom: number | undefined;
  let snapshot = {
    position,
    play: true,
    volume: video.volume,
    muted: video.muted,
    rate: video.playbackRate,
  };
  let restored = false;

  function dispose() {
    if (signal.aborted) return;
    lifetime.abort();
    window.clearTimeout(timer);
    source?.abort();
    hls?.destroy();
    hls = undefined;
    video.removeAttribute("src");
    video.load();
  }

  function fail(message: string) {
    if (signal.aborted) return;
    onRestoring(true);
    dispose();
    onError(message, snapshot.position);
  }

  // seeking/seeked나 manifest 성공만으로는 연속 실패 구간을 끝내지 않는다.
  video.addEventListener(
    "playing",
    () => {
      if (restored) playingFrom = video.currentTime;
    },
    { signal },
  );
  video.addEventListener(
    "seeking",
    () => {
      playingFrom = undefined;
    },
    { signal },
  );
  video.addEventListener(
    "timeupdate",
    () => {
      if (
        restored &&
        !video.paused &&
        !video.seeking &&
        playingFrom !== undefined &&
        video.currentTime > playingFrom
      ) {
        attempts = 0;
        playingFrom = undefined;
      }
    },
    { signal },
  );

  const failed = "재생을 복구하지 못했습니다. 다시 시도해 주세요.";
  const network = "네트워크 연결을 확인하고 다시 시도해 주세요.";

  void import("hls.js")
    .then(({ default: Hls }) => {
      if (signal.aborted) return;

      function renew() {
        if (signal.aborted || renewing) return;
        if (attempts >= 2) return fail(failed);
        renewing = true;
        if (restored) {
          snapshot = {
            position: video.currentTime,
            play: !video.paused,
            volume: video.volume,
            muted: video.muted,
            rate: video.playbackRate,
          };
        }
        restored = false;
        playingFrom = undefined;
        onRestoring(true);
        source?.abort();
        hls?.stopLoad();
        video.pause();
        if (attempts === 0) void issue();
        else timer = window.setTimeout(issue, 1000);
      }

      async function issue() {
        attempts++;
        // POST 최대 2회 × 10초 + 두 번째 시도 전 1초 대기.
        const request = new AbortController();
        const abort = () => request.abort();
        signal.addEventListener("abort", abort);
        timer = window.setTimeout(abort, 10000);
        let url: string;
        try {
          ({ url } = await getEpisodeStreamUrl(episodeId, request.signal));
          if (signal.aborted) return;
          if (!url?.includes(".m3u8")) return fail(failed);
          window.clearTimeout(timer);
        } catch (error) {
          if (signal.aborted) return;
          window.clearTimeout(timer);
          if (error instanceof PlayerApiError) {
            if (
              error.status === 401 ||
              (error.status === 403 && error.message.includes("로그인"))
            ) {
              return fail("로그인이 필요합니다. 다시 로그인해 주세요.");
            }
            if (error.status === 403)
              return fail("재생 권한이 없습니다. 멤버십을 확인해 주세요.");
            if (error.status === 404)
              return fail("지금은 볼 수 없는 작품입니다.");
            if (error.status === 409)
              return fail(concurrentStreamMessage(error));
            if (error.status < 500) return fail(failed);
          }
          if (attempts < 2) timer = window.setTimeout(issue, 1000);
          else fail(error instanceof SyntaxError ? failed : network);
          return;
        } finally {
          signal.removeEventListener("abort", abort);
        }
        connect(url);
      }

      function connect(url: string) {
        hls?.destroy();
        renewing = false;
        source = new AbortController();
        const active = source.signal;
        video.addEventListener(
          "loadedmetadata",
          () => {
            const end = Number.isFinite(video.duration)
              ? Math.max(0, video.duration - 0.1)
              : Infinity;
            if (snapshot.position > 0)
              video.currentTime = Math.min(snapshot.position, end);
            if (attempts) {
              video.volume = snapshot.volume;
              video.muted = snapshot.muted;
              video.playbackRate = snapshot.rate;
            }
            restored = true;
            onRestoring(false);
            if (snapshot.play)
              void video.play().catch(() => {
                /* 자동 재생 차단 시 재생 버튼으로 재개 */
              });
          },
          { once: true, signal: active },
        );

        if (!Hls.isSupported()) {
          // 네이티브 HLS는 세그먼트 상태를 노출하지 않는다.
          const check = () => {
            if (expired(url)) renew();
          };
          video.addEventListener("play", check, { signal: active });
          video.addEventListener("seeking", check, { signal: active });
          video.addEventListener("waiting", check, { signal: active });
          video.addEventListener(
            "error",
            () => {
              const code = video.error?.code;
              if (expired(url) && (code === 2 || code === 4)) renew();
              else if (code !== 1) fail(code === 2 ? network : failed);
            },
            { signal: active },
          );
          video.src = url;
          return;
        }

        const instance = new Hls({ startPosition: snapshot.position });
        hls = instance;
        instance.on(Hls.Events.MANIFEST_PARSED, () => {
          if (!active.aborted) onLevels(instance);
        });
        instance.on(Hls.Events.ERROR, (_event, data) => {
          if (active.aborted) return;
          if (
            data.type === Hls.ErrorTypes.NETWORK_ERROR &&
            data.response?.code === 403
          ) {
            if (expiredResponse(data, url)) renew();
            else fail(failed);
            return;
          }
          if (!data.fatal) return;
          if (data.type === Hls.ErrorTypes.NETWORK_ERROR) {
            // 첫 재생목록을 못 받았으면 startLoad 가 다시 받을 것이 없어 아무 일도 하지 않는다.
            if (instance.levels.length === 0) fail(network);
            else instance.startLoad();
          } else if (data.type === Hls.ErrorTypes.MEDIA_ERROR)
            instance.recoverMediaError();
          else fail(failed);
        });
        instance.loadSource(url);
        instance.attachMedia(video);
      }
      connect(initialUrl);
    })
    .catch(() => fail(failed));

  return dispose;
}
