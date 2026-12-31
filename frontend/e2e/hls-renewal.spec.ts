import { expect, test, type Page } from "@playwright/test";

// 48 kHz MPEG-1 Layer III 무음 프레임 250개 (6초). 실제 MSE와 hls.js를 거친다.
const frame = Buffer.alloc(384);
frame.set([0xff, 0xfb, 0x94, 0x00]);
const segment = Buffer.concat(Array(250).fill(frame));
const start = Date.UTC(2026, 0, 1);
const player = "/player?episodeId=4&animeId=1";

async function setup(page: Page, scenario = "") {
  const state = {
    issues: 0,
    issueMethods: [] as string[],
    rejected: 0,
    saved: [] as number[],
    now: start,
    levels: [] as string[],
    deny: 0,
    repeat: false,
    heartbeatStatus: 200,
    heartbeats: 0,
  };
  await page.clock.install({ time: start });
  await page.clock.setFixedTime(start);
  if (scenario === "native") {
    await page.addInitScript(() => {
      Object.defineProperty(window, "MediaSource", { value: undefined });
    });
  }
  if (scenario === "quality") {
    await page.addInitScript(() =>
      localStorage.setItem("player_videoQuality", "720p"),
    );
  }
  await page.route("**/api/**", (route) => {
    const path = new URL(route.request().url()).pathname;
    if (path.endsWith("/profile"))
      return route.fulfill({ json: { id: 1, username: "viewer" } });
    if (path.endsWith("/heartbeat")) {
      state.heartbeats++;
      return route.fulfill({
        status: state.heartbeatStatus,
        json: { code: "CONCURRENT_STREAM_LIMIT", limit: 1 },
      });
    }
    if (path.endsWith("/stream-url")) {
      state.issues++;
      state.issueMethods.push(route.request().method());
      if (state.deny)
        return route.fulfill({
          status: state.deny,
          json: { error: "재생 권한이 없습니다.", limit: 1 },
        });
      return route.fulfill({
        json: {
          url: `/media/master.m3u8${scenario === "native" ? ".mp3" : ""}?e=${state.now / 1000 + 3600}`,
        },
      });
    }
    if (
      scenario === "resume" &&
      path.endsWith("/progress") &&
      route.request().method() === "GET"
    )
      return route.fulfill({ json: { positionSec: 120, durationSec: 4800 } });
    if (path.endsWith("/progress") && route.request().method() === "POST")
      state.saved.push(route.request().postDataJSON().positionSec);
    return route.fulfill({ json: { items: [] } });
  });
  let release!: () => void;
  const ready = new Promise<void>((resolve) => {
    release = resolve;
  });
  await page.route("**/media/**", async (route) => {
    const url = new URL(route.request().url());
    if (scenario === "native") {
      const offset = Number(
        route
          .request()
          .headers()
          .range?.match(/bytes=(\d+)/)?.[1] ?? 0,
      );
      return route.fulfill({
        status: 206,
        headers: {
          "accept-ranges": "bytes",
          "content-range": `bytes ${offset}-${segment.length - 1}/${segment.length}`,
        },
        contentType: "audio/mpeg",
        body: segment.subarray(offset),
      });
    }
    if (scenario === "concurrent" && state.issues === 1) {
      if (url.pathname.endsWith("master.m3u8"))
        return route.fulfill({
          body: '#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="main",DEFAULT=YES,AUTOSELECT=YES,URI="audio.m3u8"\n#EXT-X-STREAM-INF:BANDWIDTH=128000,AUDIO="audio"\nlow.m3u8\n',
        });
      state.rejected++;
      if (state.rejected === 2) release();
      await ready;
      return route.fulfill({ status: 403, body: "expired" });
    }
    if (url.pathname.endsWith("high.m3u8") || url.pathname.endsWith("low.m3u8"))
      state.levels.push(url.pathname);
    if (!state.rejected && url.pathname.endsWith(scenario) && scenario) {
      state.rejected++;
      return route.fulfill(
        scenario === "0.mp3"
          ? { status: 503 }
          : { status: 403, body: "expired" },
      );
    }
    // 시간 이동 전에 이미 시작된 앞부분 프리페치는 정상 응답한다.
    const index = Number(url.pathname.match(/(\d+)\.mp3$/)?.[1]);
    if (scenario === "resume" && state.issues === 1 && index === 251) {
      await ready;
      return route.fulfill({ status: 403, body: "expired" });
    }
    if (
      (index >= 600 && Number(url.searchParams.get("e")) * 1000 < state.now) ||
      (state.repeat && state.issues > 1 && index >= 600)
    ) {
      state.rejected++;
      return route.fulfill({ status: 403, body: "expired" });
    }
    if (url.pathname.endsWith(".mp3"))
      return route.fulfill({ contentType: "audio/mpeg", body: segment });
    const body = url.pathname.endsWith("master.m3u8")
      ? `#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=128000\nlow.m3u8${url.search}\n` +
        (scenario === "quality"
          ? `#EXT-X-STREAM-INF:BANDWIDTH=512000\nhigh.m3u8${url.search}\n`
          : "")
      : "#EXTM3U\n#EXT-X-TARGETDURATION:6\n" +
        Array.from(
          { length: 800 },
          (_, i) => `#EXTINF:6,\n${i}.mp3${url.search}\n`,
        ).join("") +
        "#EXT-X-ENDLIST\n";
    return route.fulfill({
      contentType: "application/vnd.apple.mpegurl",
      body,
    });
  });

  await page.goto(player, { waitUntil: "domcontentloaded" });
  const video = page.locator("video");
  await video.evaluate((v: HTMLVideoElement) => {
    v.muted = true;
    void v.play().catch(() => {});
  });
  if (scenario.endsWith(".m3u8"))
    await expect.poll(() => state.issues, { timeout: 4000 }).toBe(2);
  await expect
    .poll(() => video.evaluate((v: HTMLVideoElement) => v.currentTime))
    .toBeGreaterThan(0);
  if (!scenario.endsWith(".m3u8") && scenario !== "concurrent")
    expect(state.issues).toBe(1);
  return {
    state,
    video,
    release,
    async expire(position = 3700) {
      state.now += 3601000;
      await page.clock.setFixedTime(state.now);
      await video.evaluate((v: HTMLVideoElement, t) => {
        v.currentTime = t;
      }, position);
    },
  };
}

for (const paused of [false, true]) {
  test(`만료 후 탐색 시 위치와 ${paused ? "일시정지" : "재생"} 상태를 유지한다`, async ({
    page,
  }) => {
    const { state, video, expire } = await setup(page);
    await video.evaluate((v: HTMLVideoElement, pause) => {
      if (pause) v.pause();
      v.volume = 0.4;
      v.playbackRate = 1.5;
    }, paused);
    await expire();

    await expect.poll(() => state.rejected).toBeGreaterThan(0);
    await expect.poll(() => state.issues, { timeout: 4000 }).toBe(2);
    expect(state.issueMethods).toEqual(["POST", "POST"]);
    await expect
      .poll(() => video.evaluate((v: HTMLVideoElement) => v.readyState))
      .toBeGreaterThanOrEqual(3);
    await expect(video).toHaveJSProperty("paused", paused);
    await expect(video).toHaveJSProperty("volume", 0.4);
    await expect(video).toHaveJSProperty("muted", true);
    await expect(video).toHaveJSProperty("playbackRate", 1.5);
    if (paused)
      expect(
        await video.evaluate((v: HTMLVideoElement) => v.currentTime),
      ).toBeCloseTo(3700, 0);
    else
      await expect
        .poll(() => video.evaluate((v: HTMLVideoElement) => v.currentTime))
        .toBeGreaterThan(3700.1);
    await expect.poll(() => state.saved.some((t) => t >= 3700)).toBe(true);
  });
}
for (const path of ["master.m3u8", "low.m3u8", "0.mp3"]) {
  test(`${path} ${path === "0.mp3" ? "503은 재발급 없이 복구" : "만료 403은 새 URL로 복구"}`, async ({
    page,
  }) => {
    const { state } = await setup(page, path);
    expect(state.rejected).toBe(1);
    expect(state.issues).toBe(path === "0.mp3" ? 1 : 2);
  });
}

for (const [status, message, issues] of [
  [401, "로그인이 필요합니다", 2],
  [403, "멤버십을 확인", 2],
  [503, "네트워크 연결", 3],
  [409, "동시에 재생할 수 있는 1회선", 2],
] as const) {
  test(`재발급 ${status} 응답 후 안내하고 중단한다`, async ({ page }) => {
    const { state, expire } = await setup(page);
    state.deny = status;
    await expire();
    await expect(page.getByText(message, { exact: false })).toBeVisible();
    await expect(page.locator("video")).toHaveCount(0);
    expect(state.issues).toBe(issues);
    if (status === 409) {
      state.deny = 0;
      await page.getByRole("button", { name: "다시 시도" }).click();
      await expect
        .poll(() =>
          page
            .locator("video")
            .evaluate((v: HTMLVideoElement) => v.currentTime),
        )
        .toBeGreaterThan(3699);
    }
  });
}

test("새 manifest가 성공해도 세그먼트가 계속 만료되면 2회에서 멈춘다", async ({
  page,
}) => {
  const { state, expire } = await setup(page);
  state.repeat = true;
  await expire();
  await expect(page.getByText(/재생을 복구하지 못했습니다/)).toBeVisible();
  expect(state.issues).toBe(3);
  expect(state.rejected).toBeGreaterThanOrEqual(3);
});

test("실제 재생 후 다음 만료에도 다시 발급하며 선택 화질을 유지한다", async ({
  page,
}) => {
  const { state, video, expire } = await setup(page, "quality");
  for (const position of [3700, 4100, 4500]) {
    await expire(position);
    await expect
      .poll(() => video.evaluate((v: HTMLVideoElement) => v.currentTime))
      .toBeGreaterThan(position + 0.6);
  }
  expect(state.issues).toBe(4);
  expect(state.levels.filter((l) => l.endsWith("high.m3u8"))).toHaveLength(4);
});

test("서명 불일치 403은 만료 복구를 하지 않는다", async ({ page }) => {
  const { state, video } = await setup(page);
  await page.route("**/media/616.mp3*", (route) =>
    route.fulfill({ status: 403, body: "bad signature" }),
  );
  await video.evaluate((v: HTMLVideoElement) => {
    v.currentTime = 3700;
  });
  await expect(page.getByText(/재생을 복구하지 못했습니다/)).toBeVisible();
  expect(state.issues).toBe(1);
});

for (const nextEpisode of [true, false]) {
  test(`${nextEpisode ? "다른 화로 전환" : "플레이어 이탈"}하면 이전 발급을 취소한다`, async ({
    page,
  }) => {
    const { expire, state } = await setup(page);
    let release!: () => void;
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    const request = page.waitForRequest("**/episodes/4/stream-url?*");
    await page.route("**/episodes/4/stream-url?*", async (route) => {
      await held;
      await route.fulfill({ json: { url: "/media/stale.m3u8" } });
    });
    let stale = false;
    page.on("request", (r) => {
      if (r.url().includes("stale.m3u8")) stale = true;
    });
    await expire();
    await request;
    const cancelled = page.waitForEvent("requestfailed", (r) =>
      r.url().includes("episodes/4/stream-url"),
    );
    if (nextEpisode) {
      await page.evaluate(() =>
        history.pushState(null, "", "/player?episodeId=5&animeId=1"),
      );
      await expect.poll(() => state.issues).toBe(2);
    } else {
      await page
        .locator('a[href="/tags"]')
        .first()
        .evaluate((a: HTMLAnchorElement) => a.click());
      await expect(page.locator("video")).toHaveCount(0);
    }
    await cancelled;
    release();
    await page.evaluate(
      () => new Promise((resolve) => requestAnimationFrame(resolve)),
    );
    expect(stale).toBe(false);
  });
}

test("네이티브 경로에서 장시간 정지 뒤 동시 재개·탐색은 한 번만 갱신한다", async ({
  page,
}) => {
  const { state, video, expire } = await setup(page, "native");
  await video.evaluate((v: HTMLVideoElement) => v.pause());
  await expire(2);
  await video.evaluate((v: HTMLVideoElement) => {
    v.dispatchEvent(new Event("seeking"));
    v.dispatchEvent(new Event("play"));
  });
  await expect.poll(() => state.issues).toBe(2);
  await expect
    .poll(() => video.evaluate((v: HTMLVideoElement) => v.readyState))
    .toBeGreaterThanOrEqual(3);
  await expect(video).toHaveJSProperty("paused", true);
  await expect
    .poll(() => video.evaluate((v: HTMLVideoElement) => v.currentTime))
    .toBeCloseTo(2, 0);
  expect(state.issues).toBe(2);
});

test("두 하위 재생목록에서 동시에 받은 403은 한 번만 갱신한다", async ({
  page,
}) => {
  const { state } = await setup(page, "concurrent");
  expect(state.rejected).toBe(2);
  expect(state.issues).toBe(2);
});

test("이어보기 후 재생 중 다음 세그먼트가 만료돼도 저장 위치로 되돌아가지 않는다", async ({
  page,
}) => {
  const { video, state, release } = await setup(page, "resume");
  await expect
    .poll(() => video.evaluate((v: HTMLVideoElement) => v.currentTime))
    .toBeGreaterThan(120);
  await video.evaluate((v: HTMLVideoElement) => {
    v.currentTime = 1500;
  });
  await expect
    .poll(() => video.evaluate((v: HTMLVideoElement) => v.currentTime))
    .toBeGreaterThan(1500.1);
  release();
  await expect.poll(() => state.issues).toBe(2);
  await expect
    .poll(() => video.evaluate((v: HTMLVideoElement) => v.currentTime))
    .toBeGreaterThan(1501);
});

test("네이티브 경로에서 일시정지 후 만료된 URL로 재개하면 새 소스를 재생한다", async ({
  page,
}) => {
  const { state, video } = await setup(page, "native");
  await video.evaluate((v: HTMLVideoElement) => v.pause());
  state.now += 3601000;
  await page.clock.setFixedTime(state.now);
  await video.evaluate((v: HTMLVideoElement) => {
    void v.play().catch(() => {});
  });
  await expect.poll(() => state.issues).toBe(2);
  await expect
    .poll(() => video.evaluate((v: HTMLVideoElement) => v.currentTime))
    .toBeGreaterThan(0.5);
  await expect(video).toHaveJSProperty("paused", false);
});

test("heartbeat 503은 유지하고 일시정지 뒤 재개하면 409를 안내한다", async ({
  page,
}) => {
  const { state, video } = await setup(page);
  await expect.poll(() => state.heartbeats).toBeGreaterThan(0);
  for (const status of [503, 429, 404]) {
    state.heartbeatStatus = status;
    const previous = state.heartbeats;
    await page.clock.fastForward(30000);
    await expect.poll(() => state.heartbeats).toBeGreaterThan(previous);
    await expect(video).toHaveJSProperty("paused", false);
  }

  await video.evaluate((v: HTMLVideoElement) => v.pause());
  const pausedCount = state.heartbeats;
  await page.clock.fastForward(90000);
  expect(state.heartbeats).toBe(pausedCount);
  state.heartbeatStatus = 409;
  await video.evaluate((v: HTMLVideoElement) => {
    void v.play().catch(() => {});
  });
  await expect(page.getByText(/동시에 재생할 수 있는 1회선/)).toBeVisible();
  await expect(video).toHaveCount(0);
  state.heartbeatStatus = 200;
  await page.getByRole("button", { name: "다시 시도" }).click();
  await expect(video).toHaveCount(1);
});

for (const status of [503, 500, 429]) {
  test(`최초 스트림 발급 ${status}은 데모 영상으로 전환하지 않는다`, async ({
    page,
  }) => {
    await page.route("**/api/**", (route) => {
      const path = new URL(route.request().url()).pathname;
      if (path.endsWith("/profile"))
        return route.fulfill({ json: { id: 1, username: "viewer" } });
      if (path.endsWith("/stream-url"))
        return route.fulfill({
          status,
          json: { code: "REDIS_UNAVAILABLE" },
        });
      return route.fulfill({ json: { items: [] } });
    });
    await page.goto(player);
    await expect(
      page.getByText(/일시적으로 서비스를 이용할 수 없습니다/),
    ).toBeVisible();
    await expect(page.locator("video")).toHaveCount(0);
  });
}

test("이어보기 위치를 못 읽으면 재생하지 않고 안내해 저장된 위치를 지킨다", async ({
  page,
}) => {
  await setup(page);
  await page.route("**/episodes/5/progress", (route) =>
    route.fulfill({ status: 500, json: { code: "INTERNAL_ERROR" } }),
  );
  await page.goto("/player?episodeId=5&animeId=1");
  await expect(
    page.getByText(/일시적으로 서비스를 이용할 수 없습니다/),
  ).toBeVisible();
  await expect(page.locator("video")).toHaveCount(0);
});

test("첫 재생목록을 받지 못하면 안내하고 다시 시도할 수 있다", async ({
  page,
}) => {
  await setup(page);
  await page.route("**/media/master.m3u8*", (route) =>
    route.fulfill({ status: 500 }),
  );
  await page.goto("/player?episodeId=5&animeId=1");
  await expect(page.getByText(/네트워크 연결을 확인/)).toBeVisible({
    timeout: 30_000,
  });
  await expect(page.getByRole("button", { name: "다시 시도" })).toBeVisible();
});

test("단축키는 지금 위치에서 10초를 옮기고 와이드 화면을 켜고 끈다", async ({
  page,
}) => {
  const { video } = await setup(page);
  await video.evaluate((v: HTMLVideoElement) => {
    v.pause();
    v.currentTime = 100;
  });
  await expect(video).toHaveJSProperty("seeking", false);
  await page.keyboard.press("ArrowRight");
  await expect(video).toHaveJSProperty("currentTime", 110);
  await page.keyboard.press("ArrowLeft");
  await expect(video).toHaveJSProperty("currentTime", 100);

  const container = video.locator("..");
  const normal = await container.getAttribute("class");
  await page.keyboard.press("w");
  await expect(container).not.toHaveAttribute("class", normal!);
  await page.keyboard.press("w");
  await expect(container).toHaveAttribute("class", normal!);
});

test("고른 재생 속도를 다음 화와 새로고침 뒤에도 쓴다", async ({ page }) => {
  await page.addInitScript(() =>
    localStorage.setItem("player_playbackRate", "1.5"),
  );
  const { state, video } = await setup(page);
  await expect(video).toHaveJSProperty("playbackRate", 1.5);

  await page.evaluate(() =>
    history.pushState(null, "", "/player?episodeId=5&animeId=1"),
  );
  await expect.poll(() => state.issues).toBe(2);
  await expect
    .poll(() => video.evaluate((v: HTMLVideoElement) => v.readyState))
    .toBeGreaterThanOrEqual(1);
  await expect(video).toHaveJSProperty("playbackRate", 1.5);
});

for (const [status, title] of [
  [404, "볼 수 없는 작품입니다"],
  [403, "멤버십 가입이 필요합니다"],
] as const) {
  test(`최초 스트림 발급 ${status}은 "${title}"로 안내한다`, async ({
    page,
  }) => {
    await page.route("**/api/**", (route) => {
      const path = new URL(route.request().url()).pathname;
      if (path.endsWith("/profile"))
        return route.fulfill({ json: { id: 1, username: "viewer" } });
      if (path.endsWith("/stream-url"))
        return route.fulfill({
          status,
          json: { error: "재생할 수 없습니다." },
        });
      return route.fulfill({ json: { items: [] } });
    });
    await page.goto(player);
    await expect(page.getByRole("heading", { name: title })).toBeVisible();
    await expect(
      page.getByRole("heading", {
        name: /볼 수 없는 작품입니다|멤버십 가입이 필요합니다/,
      }),
    ).toHaveCount(1);
  });
}
