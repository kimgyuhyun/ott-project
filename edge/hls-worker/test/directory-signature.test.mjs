import assert from "node:assert/strict";
import { createHmac } from "node:crypto";
import test from "node:test";
import worker from "../src/worker.js";

const secret = "test-only-hls-directory";
const expiry = "1767229200";
const base = "https://media.invalid/show/v0/index.m3u8";

function signature(scope) {
  return createHmac("sha256", secret).update(`${expiry}\n${scope}`).digest("base64url");
}

function environment(t, playlist = "#EXTM3U") {
  t.mock.method(Date, "now", () => 1767225600000);
  const reads = [];
  const env = {
    SECURE_LINK_SECRET: secret,
    HLS_BUCKET: { async get(key) {
      reads.push(key);
      return key.endsWith(".m3u8") ? new Response(playlist)
        : { body: "media", writeHttpMetadata() {} };
    } },
  };
  return { reads, fetchMedia: (ref, sig) => {
    const url = new URL(ref, base);
    url.searchParams.set("e", expiry);
    url.searchParams.set("sig", sig);
    return worker.fetch(new Request(url), env);
  } };
}

test("디렉터리 서명 하나로 직계 조각 두 개를 재생한다", async (t) => {
  const { fetchMedia } = environment(t);
  const sig = signature("dir:/show/v0/");
  assert.equal(sig, "X01lyFQD9C_pHT8E24sOiposFR2wa9mXB0SpcpTUW5U");
  for (const ref of ["first.ts", "second.ts"]) {
    const response = await fetchMedia(ref, sig);
    assert.equal(response.status, 200, ref);
    assert.equal(await response.text(), "media");
  }
});

test("디렉터리 서명은 재생목록과 다른 디렉터리를 거부한다", async (t) => {
  const { fetchMedia, reads } = environment(t);
  const sig = signature("dir:/show/v0/");
  for (const ref of ["index.m3u8", "sub/part.ts", "../part.ts", "../v1/part.ts"]) {
    const response = await fetchMedia(ref, sig);
    assert.equal(response.status, 403, ref);
    assert.equal(await response.text(), "bad signature");
  }
  assert.deepEqual(reads, []);
  assert.equal((await fetchMedia("part.ts", sig)).status, 200);
});

test("기존 조각 경로 서명도 검증한다", async (t) => {
  const { fetchMedia } = environment(t);
  const sig = signature("/show/v0/part.ts");
  assert.equal((await fetchMedia("part.ts", sig)).status, 200);
  const response = await fetchMedia("other.ts", sig);
  assert.equal(response.status, 403);
  assert.equal(await response.text(), "bad signature");
});

test("조각 수와 무관하게 디렉터리 서명을 한 번 계산하고 예외 URI는 경로 서명한다", async (t) => {
  const sign = t.mock.method(crypto.subtle, "sign");
  for (const count of [0, 1, 1000]) {
    const segments = Array.from({ length: count }, (_, i) => `seg-${i}.ts?x=1`);
    const exceptions = ["child.m3u8", "sub/part.ts", "../part.ts", "../v1/part.ts"];
    const playlist = ["#EXTM3U", '#EXT-X-KEY:URI="local.key"', ...exceptions, ...segments].join("\n");
    const { fetchMedia } = environment(t, playlist);
    const before = sign.mock.callCount();
    const response = await fetchMedia(base, signature("/show/v0/index.m3u8"));
    assert.equal(response.status, 200);
    const lines = (await response.text()).split("\n");
    const refs = [lines[1].match(/URI="([^"]+)"/)[1], ...lines.slice(2, 6)];
    for (const ref of refs) {
      const url = new URL(ref, base);
      assert.equal(url.searchParams.get("sig"), signature(url.pathname));
    }
    const rewritten = lines.slice(6);
    assert.equal(rewritten.length, count);
    for (const ref of rewritten) {
      const url = new URL(ref, base);
      assert.equal(url.searchParams.get("x"), "1");
      assert.equal(url.searchParams.get("e"), expiry);
      assert.equal(url.searchParams.get("sig"), signature("dir:/show/v0/"));
    }
    assert.equal(sign.mock.callCount() - before, refs.length + (count > 0 ? 1 : 0));
  }
});
