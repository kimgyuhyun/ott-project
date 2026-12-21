/**
 * ott-hls-edge — Cloudflare Worker
 *
 * 큰 흐름
 * - R2 버킷(HLS) 앞단에서 HLS 서명(e/sig)을 검증하는 접근 게이트.
 * - 백엔드(PlaybackAuthService)는 master.m3u8 URL 하나만 서명해 발급한다.
 *   Worker 는 그 진입 요청을 검증한 뒤, 응답 플레이리스트의 하위 URI(자식
 *   재생목록·세그먼트)에 자기가 서명을 붙여 되쓴다(캐스케이드 서명).
 *   → 세그먼트마다 백엔드가 서명할 필요가 없고, 쿠키/경로깊이 규칙도 불필요.
 *
 * 서명 포맷 (경로 서명은 백엔드 HlsSignedUrlUtil 과 동일)
 * - sig = URL-safe-Base64(무패딩)( HMAC-SHA256(secret, expires + "\n" + uriPath) )
 * - uriPath = 요청 경로(도메인 제거, 선행 슬래시 포함). 예: /sintel/master.m3u8
 * - 디렉터리 서명은 uriPath 대신 dir: + 디렉터리 경로(양쪽 슬래시 포함)를 사용.
 *   직계 비재생목록 URI 라인은 서명 하나를 공유하고 나머지는 경로 서명을 유지한다.
 *   경로 서명을 먼저 검증하고 비재생목록 요청에만 디렉터리 서명을 허용한다.
 * - e = 만료 epoch(초). 만료 지나면 403.
 *
 * 시크릿
 * - env.SECURE_LINK_SECRET (wrangler secret). 백엔드 .env 값과 동일.
 */

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const pathname = url.pathname; // 예: /sintel/master.m3u8

    if (request.method === "OPTIONS") return cors(new Response(null, { status: 204 }));
    if (request.method !== "GET" && request.method !== "HEAD") {
      return cors(new Response("method not allowed", { status: 405 }));
    }

    const secret = env.SECURE_LINK_SECRET;
    if (!secret) return new Response("SECURE_LINK_SECRET not configured", { status: 500 });

    const e = url.searchParams.get("e");
    const sig = url.searchParams.get("sig");
    if (e === null || sig === null) return cors(new Response("missing token", { status: 403 }));

    const expires = Number.parseInt(e, 10);
    if (!Number.isFinite(expires) || expires * 1000 < Date.now()) {
      return cors(new Response("expired", { status: 403 }));
    }

    const hmacKey = await crypto.subtle.importKey(
      "raw", utf8(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign", "verify"]
    );
    if (!await verifySignature(e, pathname, sig, hmacKey) &&
        (pathname.endsWith(".m3u8") || !await verifySignature(e, directoryScope(directoryOf(pathname)), sig, hmacKey))) {
      return cors(new Response("bad signature", { status: 403 }));
    }

    const key = pathname.replace(/^\/+/, ""); // 선행 슬래시 제거 → R2 key
    const object = await env.HLS_BUCKET.get(key);
    if (!object) return cors(new Response("not found", { status: 404 }));

    // 플레이리스트면 하위 URI 에 캐스케이드 서명을 붙여 되쓴다.
    if (key.endsWith(".m3u8")) {
      const body = await object.text();
      const rewritten = await rewritePlaylist(body, pathname, e, hmacKey);
      return cors(
        new Response(rewritten, {
          headers: {
            "Content-Type": "application/vnd.apple.mpegurl",
            "Cache-Control": "no-store", // 서명이 만료되므로 캐시 금지
          },
        })
      );
    }

    // 세그먼트/기타 정적 리소스는 그대로 스트리밍.
    const headers = new Headers();
    object.writeHttpMetadata(headers);
    headers.set("Content-Type", contentTypeFor(key, headers.get("Content-Type")));
    headers.set("Cache-Control", "public, max-age=60");
    return cors(new Response(object.body, { headers }));
  },
};

// ── 플레이리스트 되쓰기 ───────────────────────────────────────────────

async function rewritePlaylist(text, basePathname, expires, hmacKey) {
  const baseDir = directoryOf(basePathname); // /sintel/
  let directorySignature;
  return (await Promise.all(text
    .split("\n")
    .map(async (line) => {
      const trimmed = line.trim();
      if (trimmed === "") return line;
      if (trimmed.startsWith("#")) {
        // EXT-X-KEY / EXT-X-MEDIA 등 태그 내부 URI="..." 도 서명.
        if (trimmed.includes('URI="')) return signUriAttr(line, baseDir, expires, hmacKey);
        return line;
      }
      // URI 라인(자식 재생목록 또는 세그먼트)
      const abs = resolvePath(baseDir, trimmed);
      if (abs === null) return line; // 외부 절대 URL 은 서명 불가 → 그대로
      if (!abs.endsWith(".m3u8") && directoryOf(abs) === baseDir) {
        directorySignature ??= sign(expires, directoryScope(baseDir), hmacKey);
        return trimmed + token(trimmed, expires, await directorySignature);
      }
      return trimmed + await appendToken(trimmed, abs, expires, hmacKey);
    }))).join("\n");
}

async function signUriAttr(line, baseDir, expires, hmacKey) {
  const replacements = await Promise.all(Array.from(line.matchAll(/URI="([^"]+)"/g), async ([match, ref]) => {
    const abs = resolvePath(baseDir, ref);
    if (abs === null) return match;
    return `URI="${ref}${await appendToken(ref, abs, expires, hmacKey)}"`;
  }));
  let index = 0;
  return line.replace(/URI="([^"]+)"/g, () => replacements[index++]);
}

async function appendToken(ref, absPath, expires, hmacKey) {
  return token(ref, expires, await sign(expires, absPath, hmacKey));
}

function token(ref, expires, signature) {
  const sep = ref.includes("?") ? "&" : "?";
  return `${sep}e=${expires}&sig=${signature}`;
}

async function sign(expires, scope, hmacKey) {
  const signature = await crypto.subtle.sign("HMAC", hmacKey, utf8(`${expires}\n${scope}`));
  return base64url(new Uint8Array(signature));
}

function directoryOf(pathname) {
  return pathname.slice(0, pathname.lastIndexOf("/") + 1);
}

function directoryScope(dir) {
  // 경로 서명은 항상 "/"로 시작하므로 "dir:" 접두어와 겹치지 않는다.
  return `dir:${dir}`;
}

// baseDir 기준 상대참조를 절대 경로(선행 슬래시)로 해석. 외부 절대 URL 이면 null.
function resolvePath(baseDir, ref) {
  if (/^https?:\/\//i.test(ref)) return null;
  const path = ref.split(/[?#]/, 1)[0];
  const raw = path.startsWith("/") ? path : baseDir + path;
  const parts = [];
  for (const seg of raw.split("/")) {
    if (seg === "" || seg === ".") continue;
    if (seg === "..") parts.pop();
    else parts.push(seg);
  }
  return "/" + parts.join("/");
}

// ── 서명 (백엔드와 동일 포맷) ─────────────────────────────────────────

async function verifySignature(e, pathname, sig, hmacKey) {
  if (!/^\d+$/.test(e) || !/^[A-Za-z0-9_-]{43}$/.test(sig)) return false;
  const bytes = Uint8Array.from(atob(sig.replace(/-/g, "+").replace(/_/g, "/") + "="), c => c.charCodeAt(0));
  if (base64url(bytes) !== sig) return false;
  return crypto.subtle.verify("HMAC", hmacKey, bytes, utf8(`${e}\n${pathname}`));
}

function utf8(str) {
  return new TextEncoder().encode(str);
}

function base64url(bytes) {
  let bin = "";
  for (let i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
  return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function contentTypeFor(key, existing) {
  if (key.endsWith(".ts")) return "video/mp2t";
  if (key.endsWith(".m3u8")) return "application/vnd.apple.mpegurl";
  if (key.endsWith(".m4s") || key.endsWith(".mp4")) return "video/mp4";
  if (key.endsWith(".vtt")) return "text/vtt";
  return existing || "application/octet-stream";
}

function cors(resp) {
  const h = new Headers(resp.headers);
  h.set("Access-Control-Allow-Origin", "*");
  h.set("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS");
  h.set("Access-Control-Allow-Headers", "Range");
  h.set("Access-Control-Expose-Headers", "Content-Length, Content-Range");
  return new Response(resp.body, { status: resp.status, headers: h });
}
