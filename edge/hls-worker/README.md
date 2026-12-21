# ott-hls-edge (Cloudflare Worker)

R2 HLS 버킷 앞단에서 HMAC-SHA256 서명(`e`/`sig`)을 검증하는 접근 게이트.

## 동작

1. 백엔드(`PlaybackAuthService`)가 `master.m3u8` URL 하나만 서명해 발급.
2. Worker 가 진입 요청의 `e`/`sig` 를 검증(만료·서명).
3. 통과하면 R2 에서 객체를 서빙. 응답이 `.m3u8` 이면 하위 URI(자식
   재생목록·세그먼트)에 **Worker 가 직접 서명을 붙여 되쓴다**(캐스케이드).
   → 세그먼트마다 백엔드 서명 불필요, 쿠키/경로깊이 규칙 불필요.

경로 서명 포맷은 백엔드 `HlsSignedUrlUtil` 과 동일:
`sig = urlsafe-base64-nopad(HMAC-SHA256(secret, expires + "\n" + uriPath))` (UTF-8, 43자).

같은 디렉터리의 직계 비재생목록 URI 라인은 `expires + "\n" + "dir:" + directoryPath` 메시지로 계산한 서명 하나를 공유한다. 디렉터리 경로는 선행·후행 슬래시를 포함한다. 재생목록, 다른 디렉터리 및 태그 URI 속성은 경로 서명을 유지한다.

Worker는 기존 경로 서명을 먼저 검증하고 실패한 비재생목록 요청에만 디렉터리 서명을 검증한다. 기존 st만 있는 요청은 403 missing token으로 거부한다. [ADR 0019](../../docs/adr/0019-hls-directory-signature.md) 참고.

## 배포

```bash
npm i -g wrangler          # 최초 1회
wrangler login             # 브라우저로 CF 계정 인증(네임서버 등록 불필요)

# wrangler.toml 의 bucket_name 을 실제 HLS 버킷명으로 확인/수정

wrangler secret put SECURE_LINK_SECRET   # 백엔드 .env 값과 동일하게 입력
wrangler deploy
```

배포 후 주소: `https://ott-hls-edge.<계정>.workers.dev` (커스텀 도메인 불필요).

## 전환 배포와 롤백

1. `feat/hls-hmac-signature` 브랜치의 Worker를 이 디렉터리에서 `wrangler deploy`로 먼저 배포한다. 기존 MD5 URL도 재생된다.
2. 실제 Worker 주소에 만료되지 않은 e와 임의의 sig만 붙여 요청한다. 신규 Worker는 403 bad signature, 이전 Worker는 403 missing token을 반환한다.

   PowerShell에서 실제 Worker 주소로 바꿔 실행한다.

   ```powershell
   $expiry = [DateTimeOffset]::UtcNow.AddMinutes(5).ToUnixTimeSeconds()
   curl.exe -i "https://<worker>/probe.m3u8?e=$expiry&sig=invalid"
   ```

3. 새 Worker를 확인한 뒤 첫 PR을 병합한다. 먼저 병합하면 신규 URL은 이전 Worker에서 403이 된다.
4. 롤링 배포 중 이전 앱은 st, 신규 앱은 sig를 발급하고 Worker는 둘 다 검증한다.
5. 두 앱 교체 완료 후 1시간을 기다린다. 실제 재생을 확인하고 `chore/hls-remove-md5` 브랜치의 Worker를 배포한 뒤 두 번째 PR을 병합한다.

두 번째 Worker 배포 전에는 백엔드만 이전 버전으로 롤백한다. 두 번째 Worker 배포 후에는 첫 브랜치의 Worker를 먼저 배포하고 백엔드를 롤백한다. HMAC URL을 발급하는 백엔드가 실행 중이면 전환 전 Worker로 롤백하지 않는다.

## 레포 밖 전제 (적용 완료, 깨지면 안 되는 것)

- R2 버킷 **공개 접근(r2.dev / Public URL) 차단** — Worker 가 유일한 경로.
  이게 다시 켜지면 서명 전체가 무력화된다.
- DB `episodes.video_url` 베이스가 Worker 주소를 가리킨다.
- `SECURE_LINK_SECRET` 이 백엔드 `.env.enc` 와 Worker secret 양쪽에 동일 값으로 존재.
  한쪽만 바꾸면 전 재생이 403 이 된다.

설계 배경과 캐스케이드를 택한 이유는 `docs/streaming.md`.

## 로컬 확인

`wrangler dev` 로 띄운 뒤, 백엔드가 발급한 `master.m3u8?e=..&sig=..` 를 그대로
요청하면 200 + 되쓰인 플레이리스트, 위조/만료 토큰은 403 이 나와야 한다.
