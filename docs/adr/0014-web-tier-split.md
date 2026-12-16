# 0014. 백엔드를 frontend 와 다른 망에 두고 nginx 만 양쪽에 붙인다

- 상태: 채택 (2026-12-15)
- 관련: `docker-compose.netlock.yml`, `docker-compose.ha.yml`, `nginx/nginx.prod.ha.conf`, `nginx/nginx.prod.conf`,
  `deploy-rolling.ps1`, `deploy.ps1`, `.github/workflows/cd.yml`, [0001](0001-frontend-egress-block.md), [0012](0012-published-containers-keep-egress.md)

## 배경

netlock 은 frontend 의 아웃바운드를 끊고(0001) 데이터 계층(`data`)·관측(`obs`)·프록시(`proxy`)를 frontend 없는 망으로
나눴지만, 웹 계층 `default` 에는 nginx·frontend·ott-app·ott-app-2 가 함께 있었다. 2026-06 에 두 번 뚫린 것이 frontend 다.

frontend 컨테이너에서 실측한 결과(2026-12-15):

| 요청 (frontend → 백엔드 직접) | ott-app | ott-app-2 |
|---|---|---|
| GET /actuator/health | 200 | 200 |
| GET /actuator/prometheus | 200 (약 93KB) | 200 |
| GET /actuator/metrics | 200 (약 8KB) | 200 |

actuator 의 `permitAll` 근거는 "내부망 전용"이었는데, 그 내부망에 frontend 가 있었다. nginx 를 거치지 않으면
`limit_req` 를 건너뛰고, 백엔드가 그대로 믿는 `X-Forwarded-For` 를 위조해 로그인 감사 기록의 IP 를 바꿀 수 있다.

## 결정

- 새 internal 망 `web-api` 를 만들고 ott-app·ott-app-2 는 `default` 대신 여기에 둔다. nginx 만 `default`·`web-api` 양쪽에 붙는다.
- 홈 화면은 서버 렌더링에서 백엔드 목록을 직접 불렀다(24시간 실측: recommended 108회, weekly 756회, 전부 ott-app 한 대로).
  이 경로는 nginx 내부 포트 8081 로 옮기고, 목록 조회 3종(GET)만 허용한다. 덕분에 이 요청도 두 인스턴스로 나뉜다.
- 배포 스크립트가 매번 확인한다: frontend → 8081 목록 200, 8081 의 actuator 404, frontend → 8090 직접 차단.

## 대안

| 안 | 버린 이유 |
|---|---|
| actuator 만 막기(관리 포트 분리) | 같은 컨테이너 IP 의 다른 포트라 frontend 에서 그대로 닿는다 |
| actuator 를 obs 대역으로 제한(`hasIpAddress`) | obs 서브넷이 선언돼 있지 않아 망을 다시 만들면 대역이 바뀐다. 속도 제한 우회·XFF 위조는 남는다 |
| actuator 에 Basic 인증 | actuator 만 막는다. 새 자격증명도 하나 늘어난다 |

## 결과와 남은 것

- 백엔드 8090 에 닿는 것은 nginx(`web-api`)와 prometheus(`obs`)뿐이다.
- 반영은 두 번에 나눴다. 한 번에 바꾸면 배포 중 nginx 가 백엔드와 같은 망을 잃는 순간이 생긴다(2026-08-08 크래시 루프와 같은 원인).
  되돌릴 때도 2단계(망 제거)를 먼저 되돌린다.
- base 의 app 은 dev 조합 때문에 `default` 를 유지한다. 운영에서는 netlock 의 `networks: !override` 가 목록을 대체한다.
