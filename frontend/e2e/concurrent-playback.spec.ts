import { expect, test, type Page } from "@playwright/test";
import { login } from "./support";

async function openEpisode(page: Page, episode: number) {
  const issued = page.waitForResponse(
    (response) =>
      new URL(response.url()).pathname ===
      `/api/episodes/${episode}/stream-url`,
  );
  await page.goto(`/player?episodeId=${episode}&animeId=1`);
  return issued;
}

test("같은 계정의 별도 세션은 한도를 공유하고 반납 후 재생할 수 있다", async ({
  browser,
  baseURL,
}) => {
  const first = await browser.newContext({ baseURL });
  const second = await browser.newContext({ baseURL });
  try {
    const a = await first.newPage();
    const b = await second.newPage();
    await login(a);
    await login(b);
    const forged = await a.request.post("/api/episodes/1/stream-url", {
      headers: { Origin: "https://evil.example" },
    });
    expect(forged.status()).toBe(403);
    const read = await a.request.get("/api/episodes/1/stream-url", {
      headers: { Origin: baseURL! },
    });
    expect(read.status()).toBe(405);
    const initial = await openEpisode(a, 1);
    expect(initial.status()).toBe(200);
    expect(initial.request().method()).toBe("POST");
    const id = new URL(initial.url()).searchParams.get("playbackId");
    expect(id).toBeTruthy();

    const reloaded = a.waitForResponse(
      (response) =>
        new URL(response.url()).pathname === "/api/episodes/1/stream-url",
    );
    await a.reload();
    expect((await reloaded).status()).toBe(200);
    expect(new URL((await reloaded).url()).searchParams.get("playbackId")).toBe(
      id,
    );
    const next = await openEpisode(a, 2);
    expect(next.status()).toBe(200);
    expect(new URL(next.url()).searchParams.get("playbackId")).toBe(id);

    const blocked = await openEpisode(b, 1);
    expect(blocked.status()).toBe(409);
    await expect(b.getByText(/동시에 재생할 수 있는 1회선/)).toBeVisible();

    await a.goto("/");
    await a.close();

    await expect(async () => {
      const retry = b.waitForResponse(
        (response) =>
          new URL(response.url()).pathname === "/api/episodes/1/stream-url",
      );
      await b.getByRole("button", { name: "다시 시도" }).click();
      expect((await retry).status()).toBe(200);
    }).toPass({ timeout: 10000 });
    const secondId = new URL(blocked.url()).searchParams.get("playbackId");
    await b.goto("/");
    const cleanup = await b.request.post("/api/playback/release", {
      headers: { Origin: baseURL! },
      data: { playbackId: secondId },
    });
    expect(cleanup.ok()).toBe(true);
  } finally {
    await first.close();
    await second.close();
  }
});

test("익명 시청 자리 변경은 차단한다", async ({ request, baseURL }) => {
  for (const path of ["heartbeat", "release"]) {
    const response = await request.post(`/api/playback/${path}`, {
      headers: { Origin: baseURL! },
      data: {},
    });
    expect(response.status()).toBe(401);
  }
});
