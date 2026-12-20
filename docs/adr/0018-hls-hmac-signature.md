# 0018. HLS 서명을 HMAC-SHA256으로 전환한다

- 상태: 채택
- 관련: [0008](0008-hls-cascade-signing.md), [0015](0015-hls-url-renewal.md), [0017](0017-concurrent-stream-limit.md)

## 배경

기존 MD5 서명은 만료 시각과 경로 뒤에 시크릿을 붙여 해시한다. MD5 충돌 공격으로 이 서명을 바로 위조할 수 없고 시크릿이 끝에 있어 길이 확장 공격도 그대로 적용되지 않는다. 메시지 인증용 표준 방식으로 전환하고 직접 구현한 MD5 코드를 제거하며 서명 길이를 128비트에서 256비트로 늘리는 것이 목적이다.

## 결정

기존 SECURE_LINK_SECRET을 HMAC-SHA256 키로 사용한다. UTF-8 메시지는 만료 시각 문자열 + LF + 경로이고, 결과는 URL-safe Base64 무패딩 43자다. 파라미터 e와 sig를 사용한다. 백엔드는 JDK Mac, Worker는 Web Crypto를 쓴다. 0008의 캐스케이드와 0015의 1시간 TTL을 유지하며 사용자 또는 세션 ID는 메시지에 포함하지 않는다.

| 대안 | 판단 |
|---|---|
| MD5 유지 | 직접 구현 유지와 128비트 서명 |
| HMAC-SHA256 | 메시지 인증 표준, 양쪽 기본 API로 구현 가능 |
| JWT | 경로와 만료만 필요한 URL에 토큰 형식 및 헤더가 추가됨 |
| Ed25519 | 공개키 검증의 장점이 있으나 캐스케이드 서명 때문에 Worker도 서명 키가 필요함 |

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


## 검증

고정 벡터는 독립 구현인 Node crypto로 계산했다.

```text
node -e "console.log(require('crypto').createHmac('sha256','test-only-hls-key').update('1767229200\n/show/master.m3u8').digest('base64url'))"
K19xVhfPtTQ-2k5BlPTeUgMfiC8zOs83a2lr6cVQXZw
```

Node 22.17.0에서 가짜 R2가 반환한 1,000개 세그먼트 재생목록을 요청하고 응답 본문을 읽기까지 측정했다. 각 구현을 2회 예열하고 10회 측정했다. 중앙값은 기존 MD5 3.85ms, HMAC 12.82ms다. 로컬 Node 실측이며 Workers 런타임 지연은 별도 확인이 필요하다.

## 한계

백엔드와 Worker는 같은 시크릿을 공유한다. 발급된 URL을 공유하면 만료 전까지 재생할 수 있다. 기존 0008, 0015, 0017의 접근 제어 및 만료 정책을 따른다.
