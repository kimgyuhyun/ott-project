import assert from "node:assert/strict";
import { createHash, createHmac, randomUUID } from "node:crypto";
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

  for (const [hours, legacy] of [[1, false], [6, true]]) {
    now = start;
    const master = new URL("https://media.invalid/show/master.m3u8");
    const expiry = String(start / 1000 + hours * 3600);
    master.searchParams.set("e", expiry);
    master.searchParams.set(
      legacy ? "st" : "sig",
      legacy ? createHash("md5").update(`${expiry}${master.pathname} ${secret}`).digest("base64url")
        : createHmac("sha256", secret).update(`${expiry}\n${master.pathname}`).digest("base64url"),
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
      assert.equal(child.searchParams.get("sig").length, 43);
      assert.equal(child.searchParams.has("st"), false);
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

test("고정 벡터, URI 속성 및 상대 경로와 쿼리의 서명을 검증한다", async (t) => {
  t.mock.method(Date, "now", () => 1767225600000);
  const secret = "test-only-hls-key";
  const expiry = "1767229200";
  const master = new URL("https://media.invalid/show/master.m3u8?e=1767229200&sig=K19xVhfPtTQ-2k5BlPTeUgMfiC8zOs83a2lr6cVQXZw");
  const playlist = '#EXTM3U\n#EXT-X-KEY:URI="../key?x=1",OTHER=URI="local.key"\nlow/index.m3u8?quality=1\nhttps://external.invalid/file.ts\n';
  let reads = 0;
  const env = {
    SECURE_LINK_SECRET: secret,
    HLS_BUCKET: { async get(key) {
      reads++;
      return key === "show/master.m3u8" ? new Response(playlist)
        : { body: "media", writeHttpMetadata() {} };
    } },
  };
  const fetchMedia = url => worker.fetch(new Request(url), env);
  const response = await fetchMedia(master);
  assert.equal(response.status, 200);
  const lines = (await response.text()).split("\n");
  assert.equal(lines[0], "#EXTM3U");
  assert.equal(lines[3], "https://external.invalid/file.ts");
  assert.equal(lines[4], "");
  const refs = [...lines[1].matchAll(/URI="([^"]+)"/g)].map(match => match[1]).concat(lines[2]);
  assert.equal(refs.length, 3);
  for (const ref of refs) {
    const url = new URL(ref, master);
    assert.equal(url.searchParams.get("e"), expiry);
    assert.equal(url.searchParams.get("sig"), createHmac("sha256", secret).update(expiry + "\n" + url.pathname).digest("base64url"));
    if (!url.pathname.endsWith(".m3u8")) assert.equal((await fetchMedia(url)).status, 200);
  }
  assert.equal(new URL(refs[0], master).searchParams.get("x"), "1");
  assert.equal(new URL(refs[2], master).searchParams.get("quality"), "1");
  const before = reads;
  const invalid = [
    ["e", "1767229201"], ["e", expiry + "abc"], ["e", "abc"], ["e", ""],
    ["sig", ""], ["sig", "!".repeat(43)], ["sig", "a".repeat(42)],
    ["sig", "a".repeat(44)], ["sig", "A".repeat(43)]
  ];
  for (const [param, value] of invalid) {
    const url = new URL(master);
    url.searchParams.set(param, value);
    assert.equal((await fetchMedia(url)).status, 403, param + "=" + value);
  }
  const wrongPath = new URL(master);
  wrongPath.pathname = "/show/other.m3u8";
  assert.equal((await fetchMedia(wrongPath)).status, 403);
  const downgrade = new URL(master);
  downgrade.searchParams.set("sig", "bad");
  downgrade.searchParams.set("st", createHash("md5").update(expiry + master.pathname + " " + secret).digest("base64url"));
  const rejected = await fetchMedia(downgrade);
  assert.equal(rejected.status, 403);
  assert.equal(await rejected.text(), "bad signature");
  assert.equal(reads, before);
});
