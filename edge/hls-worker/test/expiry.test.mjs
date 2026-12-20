import assert from "node:assert/strict";
import { createHash, randomUUID } from "node:crypto";
import test from "node:test";
import worker from "../src/worker.js";

test("기존 6시간과 신규 1시간 서명은 각각의 만료 시각까지 하위 URI에 전파된다", async (t) => {
  const start = Date.UTC(2026, 0, 1);
  let now = start;
  t.mock.method(Date, "now", () => now);
  const secret = randomUUID();
  let reads = 0;
  const env = {
    SECURE_LINK_SECRET: secret,
    HLS_BUCKET: {
      async get(key) {
        reads++;
        if (key === "show/master.m3u8")
          return new Response("#EXTM3U\nlow/index.m3u8");
        if (key === "show/low/index.m3u8")
          return new Response("#EXTM3U\npart.ts");
        assert.equal(key, "show/low/part.ts");
        return { body: "media", writeHttpMetadata() {} };
      },
    },
  };
  const fetchMedia = (url) => worker.fetch(new Request(url), env);

  for (const hours of [1, 6]) {
    now = start;
    const master = new URL("https://media.invalid/show/master.m3u8");
    const expiry = String(start / 1000 + hours * 3600);
    master.searchParams.set("e", expiry);
    master.searchParams.set(
      "st",
      createHash("md5")
        .update(`${expiry}${master.pathname} ${secret}`)
        .digest("base64url"),
    );

    const urls = [master];
    for (const parent of [0, 1]) {
      const response = await fetchMedia(urls[parent]);
      assert.equal(response.status, 200);
      const child = new URL(
        (await response.text()).split("\n")[1],
        urls[parent],
      );
      assert.equal(child.searchParams.get("e"), expiry);
      urls.push(child);
    }
    now = Number(expiry) * 1000 - 1;
    for (const url of urls) assert.equal((await fetchMedia(url)).status, 200);
    now += 2;
    const before = reads;
    for (const url of urls) {
      const response = await fetchMedia(url);
      assert.equal(response.status, 403);
      assert.equal(await response.text(), "expired");
    }
    assert.equal(reads, before);
  }
});
