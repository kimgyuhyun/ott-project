# 이슈 #272 — 결제 재시도 중인 구독을 해지할 수 없음

> GitHub: https://github.com/kimgyuhyun/ott-project/issues/272
> PRD: 없음
> 상태: 시나리오 승인

## 시그니처

### 관련 ADR

ADR 0004의 RabbitMQ 지연 큐와 ADR 0007의 정기결제 스윕 배치를 사용한다. 해지는 PostgreSQL의 구독 행에 대기형 비관적 락(다른 트랜잭션이 행을 변경하는 동안 기다리는 DB 잠금)을 잡고, 기본 키 오름차순으로 조회한 뒤 상태와 기간을 판단한다. 트랜잭션의 잠금 대기 상한은 기존 `UserRepository.limitLockWait("5s")`로 설정한다. 청구 확정 직후에는 연장된 기간을 읽어 말일 해지를 예약해야 하므로 재청구용 즉시 실패 락과 별도 조회를 둔다.

### 타입

| 위치 | 메서드 | 계약 |
| --- | --- | --- |
| `MembershipCommandService` | `void cancel(Long userId, MembershipCancelMembershipRequestDto req)` | 유효한 `ACTIVE` 전부를 말일 해지로 예약하고 `PAST_DUE` 전부를 만료일과 관계없이 즉시 해지한다. |
| `MembershipSubscriptionRepository` | `List<MembershipSubscription> findAllByUserAndStatusInForUpdate(Long userId, Collection<MembershipSubscriptionStatus> statuses)` | 사용자와 상태를 기준으로 구독을 잠근다. |
| `MembershipSubscription` | `void scheduleCancellationAtPeriodEnd()` / `void applyImmediateCancellation(LocalDateTime canceledAt)` | 기존 상태 전이를 재사용한다. 즉시 해지는 `CANCELED`, `canceledAt`, `autoRenew=false`, 플랜 변경 예약 삭제를 함께 적용한다. |
| `MembershipNotificationService` | `void sendPastDueCancellation(User user)` | 해지된 `PAST_DUE`가 하나 이상이면 사용자에게 전용 안내 한 통을 커밋 뒤 발송한다. 기존 말일 해지 메일은 기존 메서드로 발송한다. |
| `MembershipQueryMapper` | `UserMembershipDto findMyMembership(Long userId, LocalDateTime now)` | 매퍼에서 `PAST_DUE`는 만료일과 관계없이 조회한다. |

`POST /api/memberships/cancel`은 기존 요청 DTO(계층 간에 데이터를 옮기는 타입)와 선택 입력인 `idempotencyKey`(같은 요청을 중복 처리하지 않기 위한 값)를 받는다. 해지 API와 `GET /api/users/me/membership`의 성공 응답은 기존 `UserMembershipDto`를 쓴다.

### 에러 케이스

| 상황 | 처리 | HTTP |
| --- | --- | --- |
| 해지 대상이 없고 이미 처리한 멱등 키가 아님 | `ResponseStatusException`, `유효한 구독이 없습니다.` | 400 |
| 상대 트랜잭션의 락이 대기 상한 안에 풀림 | 최신 행으로 해지 계속 | 200 |
| 락 대기 상한 초과 | 트랜잭션 롤백 및 기존 예외 처리 | 기존 매핑 |

### 컴포넌트 Props

기존 `MembershipManagePage()`를 사용한다. 해지 후 화면의 구분 방식은 프론트 구현 전 승인 게이트 ③에서 정한다.

## 범위 확인

1차 코드 리뷰에서 확인한 네 건의 수정 범위에 `RecurringBillingService.java`를 추가했다. `.claude/harness.json`은 수동 TDD 루프용 설정으로 별도 셋업 커밋 `b2ab4f5`를 PR에 포함한다.

운영 코드 변경 대상은 `MembershipCommandService.java`, `MembershipSubscriptionRepository.java`, `MembershipNotificationService.java`, `MembershipQueryMapper.xml`, `frontend/src/app/(main)/membership/manage/page.tsx`다. 테스트 대상은 `PastDueSubscriptionCancelTest`, `MembershipCommandServiceTest`, `RecurringBillingServiceTest`다. 시나리오 문서 한 파일 추가는 별도 승인 범위다.

저장 구조와 API 응답 스키마는 그대로 사용한다. 청구 도중의 해지 차단, 자동 환불, 다른 구독 쓰기 경로의 락, 체크아웃·재결제, 다른 화면 분기의 정리는 범위 밖이다.

## 테스트 시나리오

### 정상

- [x] [정상] `cancel` — should return 200 and persist immediate cancellation when a batch-created past-due subscription has expired
- [x] [정상] `cancel` — should return 200 and persist immediate cancellation when a webhook-created past-due subscription has time remaining
- [x] [정상] `cancel` — should stop renewal on every eligible row when active and past-due subscriptions coexist
- [x] [정상] `cancel` — should schedule period-end cancellation and send the existing notice when the subscription is active
- [x] [정상] `retryBilling` — should skip the payment gateway when a queued retry arrives for a canceled past-due subscription
- [x] [정상] `findSubscriptionsForBilling` — should omit the canceled subscription when its next billing date has passed
- [x] [정상] `cancel` — should send one past-due cancellation email with the specified copy when multiple past-due rows are canceled
- [x] [정상] `myMembership` — should return past due when a batch-created past-due subscription has expired

### 경계

- [x] [경계] `cancel` — should wait and retain the committed active renewal when cancellation tries to read before charge finalization commits
- [x] [경계] `cancel` — should immediately cancel when the past-due subscription ends at the cancellation time
- [x] [경계] `findMyMembership` — should report past due before at and after the end time when a past-due row is present

### 예외

- [x] [예외] `cancel` — should return 400 when there is no eligible subscription

## 기존 구현으로 이미 동작하는 시나리오

| 시나리오 | 구현 위치 | 근거 |
| --- | --- | --- |
| [정상] `cancel` — should schedule period-end cancellation and send the existing notice when the subscription is active | `MembershipCommandService.java:157–166` | `MembershipCommandServiceTest.cancelSchedulesAtPeriodEndAndKeepsBenefits` |
| [정상] `retryBilling` — should skip the payment gateway when a queued retry arrives for a canceled past-due subscription | `RecurringBillingService.java:188–197`, `RecurringBillingService.java:217–226` | 기존 `pastDueCanceledByUserIsSkipped`의 `PAST_DUE` 및 `autoRenew=false` 단언을 보존하고 새 해지 결과인 `CANCELED`를 별도로 확인한다. |
| [예외] `cancel` — should return 400 when there is no eligible subscription | `MembershipCommandService.java:157–161` | `MembershipCommandServiceTest.cancelWithoutSubscriptionIsRejected` |

스윕의 기존 `sweepSkipsPastDueWithAutoRenewOff`는 자동 갱신을 끈 `PAST_DUE`를 제외하며 `autoRenew=true` 대조군은 선택한다. 이 단언을 보존하고 실제 해지 경로가 만든 `CANCELED` 행의 제외를 확인한다. 기존 두 400 재현 테스트는 예외 없음과 `autoRenew=false` 단언을 보존하며, `CANCELED`와 `canceledAt` 상태 단언을 추가한다.

## AC 대조

| AC | 확인 방법 | 커버하는 시나리오 · 근거 |
| --- | --- | --- |
| 1. 배치가 만든 만료 `PAST_DUE` 해지 | 테스트 | `cancel` batch-created. `POST` 200을 HTTP 요청으로 확인하고 변경 후 별도 조회에서 `CANCELED`, `autoRenew=false`, `canceledAt` 기록을 확인한다. |
| 2. 웹훅이 만든 만료 전 `PAST_DUE` 해지 | 테스트 | `cancel` webhook-created. AC 1과 같은 네 조건을 확인한다. 만료 전·정각·이후를 각각 웹훅·정각 경계·배치 시나리오로 확인한다. |
| 3. `ACTIVE`·`PAST_DUE` 공존 | 테스트 | `cancel` coexist. 유효한 `ACTIVE`의 상태·종료일 유지 및 말일 해지 예약, 두 `PAST_DUE`의 즉시 해지와 플랜 변경 예약 삭제, 모든 대상 행의 `autoRenew=false`를 확인한다. |
| 4. 기존 `ACTIVE` 말일 해지 | 테스트 | `cancel` existing notice. 기존 상태·혜택·알림 기대값을 그대로 검증한다. 시간 경계는 기존 유효 구독 조건을 유지한다. |
| 5. 대기 큐의 재시도 메시지 | 테스트 | `retryBilling` canceled past-due. 청구 계획 생성이나 결제 게이트웨이 호출 없이 종료하는지 확인한다. |
| 6. 스윕에서 제외 | 테스트 | `findSubscriptionsForBilling` canceled. 청구일이 지난 실제 해지 행이 빠지고 같은 시각에 청구 대상인 대조군은 선택되는지 확인한다. |
| 7. 갱신 유실 없음 | 테스트 | `cancel` charge finalization. 실제 PostgreSQL에서 별도 스레드와 트랜잭션을 사용한다. `finishCharge`가 커밋한 결제 성공, 연장된 `endAt`, `ACTIVE`, 해지로 설정된 `autoRenew=false`를 다시 읽는다. |
| 8. 청구 확정 중 해지가 대기 | 테스트 | AC 7과 같은 경합에서 해지 요청의 DB 락 대기를 관찰한 뒤 확정 트랜잭션을 커밋한다. 대기 상한 안에서 해지 요청이 HTTP 200으로 종료하는지 확인한다. 두 조건을 한 경합에서 증명한다. |
| 9. 전용 안내 한 통 | 테스트 | `cancel` specified copy. 실제 알림 서비스의 메일 제목·본문을 캡처한다. PAST_DUE만 있는 사용자의 복수 행을 해지해 전용 안내 한 통, 명시 문구, 만료일까지 혜택 유지 안내 없음, 플랜 변경 예약 삭제를 확인한다. |
| 10. 배치가 만든 `PAST_DUE` 사용자 상태 조회 | 테스트 | `myMembership` batch-created 및 `findMyMembership` 시간 경계. 실제 매퍼를 거쳐 HTTP 200의 `status=PAST_DUE`를 확인하고 DB 조회의 만료 직전·정각·직후를 확인한다. |
| 11. 관리 화면의 해지 전·후 | 수동 확인 | 아래 브라우저 확인 절에서 두 가지 `PAST_DUE` 사례의 표시와 클릭 결과를 확인한다. 허용된 프론트 변경은 페이지 한 파일이며 화면 캡처가 승인 증빙에 필요하다. |

**커버리지:** AC 11개 / 자동 테스트 시나리오 12개 / 미커버 0개 / 테스트 아닌 확인 1개

### 브라우저 확인

배치가 만든 만료 구독과 웹훅이 만든 만료 전 구독으로 관리 화면을 연다. 각 사례에서 해지 전후를 캡처한다. 만료 전 케이스와 환불·관리자 해지의 구분 방식은 게이트 ③에서 승인받는다.

`frontend/e2e/README.md`의 격리 스택을 사용한다. Compose 기본 이미지는 이전 코드이므로 현재 소스로 빌드한 이미지를 `APP_IMAGE`, `FRONT_IMAGE`로 지정한다. `frontend/e2e/seed-e2e-user.sql`로 격리 DB에 계정을 만들고 각 사례에 결제 재시도 중인 `PAST_DUE` 행 하나를 준비한다. 스윕과 경합하지 않도록 다음 청구일은 미래로 둔다. `http://127.0.0.1:8080/login`의 이메일 로그인으로 실제 세션을 만든 뒤 `/membership/manage`를 연다.

| 시점 | 확인 내용 |
| --- | --- |
| 해지 전 | `결제가 실패해 멤버십 이용이 중지되었습니다. 등록된 결제수단으로 결제를 다시 시도합니다. 해지하면 이후 결제 재시도는 진행되지 않습니다.`와 결제수단 변경·멤버십 해지 버튼이 보인다. |
| 해지 후 | `정기결제가 해지되었습니다. 결제가 완료되지 않아 현재 멤버십 혜택을 이용할 수 없습니다.`와 `새로 구독하기` 링크가 보인다. 만료 예정일까지 이용 가능 안내와 `다시 시작하기`가 표시되지 않는다. |

## 놓치기 쉬운 위험

| 위험 | 처리 | 근거 |
| --- | --- | --- |
| `finishCharge`가 연장한 기간을 해지가 되돌린다 | 시나리오 | 경합 시나리오에서 결제 성공과 연장된 기간, `ACTIVE`, `autoRenew=false`를 함께 확인한다. |
| 여러 연체 행으로 같은 메일을 여러 통 보낸다 | 시나리오 | 복수 행 해지로 전용 메일 한 통을 확인한다. |
| 이미 사용한 멱등 키가 다시 전달된다 | 이미 막힘 | `MembershipCommandService.java:135–154`의 기존 재요청 확인과 키 선삽입을 보존한다. |
| 해지에 앞서 이미 PG 호출이 시작됐다 | 범위 밖 | 결제 성공 시 `RecurringBillingService.java:421–432`가 이용 기간을 연장한다. 같은 클래스의 성공 전이는 자동갱신을 다시 켜지 않는다. |
| 만료된 `ACTIVE`가 스윕에 남아 있다 | 범위 밖 | `MembershipSubscriptionQueryMapper.xml:62–70`은 만료일을 거르지 않는다. 승인된 해지 대상은 유효한 `ACTIVE`와 전체 `PAST_DUE`다. |

## Red 기록

승인된 백엔드 테스트 클래스 3개에서 66건을 실행했다. 11건 실패, 55건 통과, 스킵 0건이다. 기존 재현 2건과 신규 HTTP 해지 2건은 400, 혼합 행 해지는 남은 `PAST_DUE`, 상태 조회는 `EXPIRED` 또는 조회 결과 없음, 경합은 해지가 DB 락을 기다리지 않아 실패했다. 즉시 해지 시각·메일·실제 해지 행에 이르는 나머지 케이스도 기존 400에서 실패했다.

### 기존 구현으로 통과

- `cancelSchedulesAtPeriodEndAndKeepsBenefits` — `MembershipCommandService.java:157–166`
- `pastDueCanceledByUserIsSkipped`, `canceledPastDueSubscriptionIsSkipped` — `RecurringBillingService.java:217–226`
- `sweepSkipsPastDueWithAutoRenewOff` — `MembershipSubscriptionQueryMapper.xml:62–70`
- `cancelWithoutSubscriptionIsRejected` — `MembershipCommandService.java:157–161`

### 선언했지만 실패 (일반 Red로 처리)

없음

### Red에서 고친 테스트

- `cancelWaitsForCommittedRenewal` — 결제 픽스처의 `createdAt`, `updatedAt`을 채워 필수 제약을 충족했다. 다시 실행하면 해지 요청이 락을 기다리지 않고 먼저 종료돼 실패한다.

기존 재현 테스트가 담긴 `6306669` 이후의 추가·변경 시험 이름을 하네스로 대조했다. 시나리오 12개와 테스트 이름 12개가 일치했다.

## Green 기록

- 해지 경로는 구독 행을 기본 키 순서로 잠근 뒤 현재 상태를 판단한다. 상태 조회는 만료로 새로 조회 대상이 된 `PAST_DUE`보다 이전부터 조회되던 행을 우선한다.
- 기존 해지 단위 테스트의 조회 스텁을 승인된 락 조회로 옮겼다. 기존 검증 단언은 유지했다. Green에서 테스트 파일 변경 없음은 `check-green-tests.mjs`로 확인했다.
- 이슈 대상 클래스 3개에서 66건 통과했다. 락을 제거한 별도 실행에서는 경합 테스트 1건이 DB 행 잠금 대기를 관찰하지 못해 실패했다. 락을 복원한 후 실행한 `gradlew test`는 Testcontainers 포함 120개 클래스, 612건 통과, 실패·오류·스킵 0건이다.
- PostgreSQL 15에 Flyway 마이그레이션 64개를 적용해 스레드 2개와 실제 커밋으로 경합을 검증했다. 착수 전 갱신 유실은 1회 중 1회(176ms)였다. 락 적용 뒤에는 1회 중 0회(259ms)였고, 최종 상태는 `ACTIVE`, `endAt=2027-01-15T16:46:47`, `autoRenew=false`, 결제 `SUCCEEDED`, 해지 응답 HTTP 200이었다.
- 브라우저 확인은 프론트 승인 뒤에 수행한다. 커버리지 측정 명령은 설정되어 있지 않다.

### 프론트 구현과 최종 검증

- 게이트 ③ 승인에 따라 관리 페이지가 `PAST_DUE` 해지 시점의 사용자와 직전 상태를 추적한다. 같은 페이지의 해지 성공 응답이 `CANCELED` 또는 `EXPIRED`이면 전용 완료 화면을 표시한다. 새 조회에서 유효한 `ACTIVE`나 새로 시작한 구독이 나타나면 조회 결과를 따른다. 새로고침, 재방문, 다른 기기에는 결과 기록이 이어지지 않는다.
- `npm run build`, TypeScript `--noEmit`, 관리 페이지 Prettier 검사 통과. `npm run lint`는 오류 0건, 경고 113건이다. 관리 페이지의 두 경고는 변경 전에도 있던 미사용 예외 변수와 `loadPaymentHistory` 효과 의존성이다.
- `spotlessCheck` 통과. Spotless가 바꾼 테스트 파일은 공백 차이만 별도 커밋했다. 하네스의 이름 대조는 Java 포맷으로 줄바꿈된 `@DisplayName` 4개를 세지 못한다. 최종 JUnit XML을 승인된 시나리오 문장과 직접 대조해 12개가 모두 실행·통과했음을 확인했다.
- 프론트 변경과 Java 포맷 적용 후 전체 백엔드 테스트를 다시 실행했다. Testcontainers를 포함해 120개 클래스의 612건 통과, 실패·오류·스킵 0건이다. 최종 경합 재실행은 갱신 유실 1회 중 0회(272ms), `ACTIVE`, `endAt=2027-01-15T16:59:11`, `autoRenew=false`, 결제 `SUCCEEDED`, 해지 응답 HTTP 200이다.
- 격리 E2E 스택에서 `9495f45`로 빌드한 백엔드와 프론트엔드를 기동했다. Chrome에서 만료일이 지난 배치 구독과 만료일 전 웹훅 구독으로 각각 실제 로그인하고 관리 화면에서 해지했다. 두 건의 해지 응답은 HTTP 200이었다.
- 두 사례 모두 해지 전 재시도 안내와 결제 수단 변경·멤버십 해지 버튼이 보였다. 해지 후에는 전용 완료 문구와 `새로 구독하기` 링크가 보였고, 만료 예정일까지 이용 가능 안내와 `다시 시작하기`는 화면에 없었다.
- 해지 API의 멤버십 상태는 배치 사례에서 `EXPIRED`, 웹훅 사례에서 `CANCELED`였다. 격리 PostgreSQL에서 두 행 모두 `CANCELED`, `auto_renew=false`, `canceled_at` 기록을 확인했다.
- 브라우저 캡처는 배치 해지 전후(`issue-272-batch-before.png`, `issue-272-batch-after.png`)와 웹훅 해지 전후(`issue-272-webhook-before.png`, `issue-272-webhook-after.png`)를 작업 보고에 첨부했다.

---

## AC 검증

> `harness:ac-verifier` 출력 원문 (2026-12-15). 구현자는 고치지 않는다. 이견은 아래 `### 구현자 이견`에만 쓴다.

2026-12-15 검증 대상은 `57c0764c5f43ae54af10249560a47f43ffd466fc`다. 아래 Java 파일명은 `backend/src/{main,test}/java/com/ottproject/ottbackend`의 각 계층, XML 파일명은 `backend/src/main/resources/mappers` 기준이다.

### AC 1 — 배치가 만든 만료 PAST_DUE 해지는 HTTP 200이고 즉시 해지 상태가 저장된다

✅ 충족
- 테스트는 `PastDueSubscriptionCancelTest.java:275`에서 배치 실패 뒤 만료된 행을 준비해 해지 API의 HTTP 200을 단언한다. `:485`에서 DB를 다시 조회해 `CANCELED`, `autoRenew=false`, `canceledAt`을 확인한다. 인증 사용자만 스텁인 MockMvc이며 서비스와 PostgreSQL은 실제 경로다. 실패한 배치의 결과 행은 `:193`의 픽스처로 준비한다.
- 구현은 `MembershipController.java:62`의 해지 요청에서 `MembershipCommandService.java:158`의 잠금 조회로 들어간다. `:164`에서 기간과 상관없이 `PAST_DUE`를 즉시 해지한다. 상태와 시각, 자동갱신 변경은 `MembershipSubscription.java:266`에서 함께 적용한다.

### AC 2 — 웹훅이 만든 만료 전 PAST_DUE 해지도 HTTP 200이고 즉시 해지 상태가 저장된다

✅ 충족
- 테스트는 `PastDueSubscriptionCancelTest.java:286`에서 만료 전 실패 상태를 재현한 행(`:205`)으로 AC 1과 같은 응답 및 DB 상태를 확인한다. `:373`은 해지 시각과 만료 시각이 정확히 같은 경우 즉시 해지와 정확한 `canceledAt`을 확인한다. 만료 전·정각·이후 모두 통과했다.
- 구현은 `MembershipCommandService.java:164`에서 동일한 `PAST_DUE` 분기로 처리한다.

### AC 3 — ACTIVE와 PAST_DUE 공존 시 각각 말일·즉시 해지하고 자동갱신이 남지 않는다

✅ 충족
- `PastDueSubscriptionCancelTest.java:295`의 실제 PostgreSQL 테스트는 유효한 `ACTIVE` 한 행과 만료 전·후 `PAST_DUE` 두 행을 한 사용자에 만든다. 요청 후 `ACTIVE`의 상태와 종료일 유지, 말일 해지 플래그, 세 행의 `autoRenew=false`를 각각 다시 조회해 확인한다.
- `MembershipSubscriptionRepository.java:72`는 후보 행을 모두 잠그고 `MembershipCommandService.java:163`은 전체 후보를 순회한다. `PAST_DUE`는 즉시 해지하고 유효한 `ACTIVE`는 말일 해지를 예약한다.

### AC 4 — 기존 ACTIVE 구독은 말일 해지 예약과 기존 안내 메일을 유지한다

⚠️ 부분 충족
- `MembershipCommandServiceTest.java:99`의 기존 기대값은 통과했다. `ACTIVE` 유지와 갱신 중단, 말일 해지 예약, 기존 안내 메서드 호출을 단언한다. `PastDueSubscriptionCancelTest.java:295`에서 종료일 보존도 확인했다. `MembershipCommandService.java:167`은 기존 `MembershipSubscriptionRepository.java:37`과 같은 기간 조건을 사용하고 `MembershipNotificationService.java:43`의 기존 메일을 보낸다.
- 기간 조건이 해지 서비스에 옮겨졌고 `ACTIVE`의 만료 정각에는 예약하지만 직후에는 거절해야 한다. 자동화는 기간 안쪽의 `ACTIVE`와 구독이 없을 때의 400만 확인한다. 두 테스트 파일에 대한 `rg -n -i 'cancel.*(endtime|expir|boundar)|만료.*(정각|직전|직후)|정각.*해지|cancelWithoutSubscription'` 결과에는 `cancelWithoutSubscriptionIsRejected`와 `PAST_DUE` 시간 경계만 있었다. AC 대조표에 기간 조건 유지가 적혀 있으나 경계 테스트는 없다.

### AC 5 — 해지된 PAST_DUE에 대한 대기 큐 재시도는 PG를 호출하지 않는다

✅ 충족
- `RecurringBillingServiceTest.java:230`은 실제 엔티티 해지 전이로 만든 `CANCELED` 행과 일치하는 재시도 횟수를 넣어 `retryBilling`을 호출한다. 행 잠금 조회는 일어나고 결제수단 조회, PG 및 결제 선기록은 호출되지 않는다. `:219`는 `PAST_DUE` 상태에서 자동갱신만 꺼진 기존 경우를 확인한다.
- `BillingRetryConsumer.java:32`의 소비자 위임 이후 `RecurringBillingService.java:188`에서 `prepareRetry`가 `null`을 반환하면 PG 호출 전 종료한다. `:224`가 상태 또는 자동갱신으로 차단한다.
- 변이에서 상태·자동갱신 가드 전체를 삭제했다. `CANCELED` 테스트는 `finishCharge`에 들어가 행 잠금 조회가 두 번 발생해 실패했고, 자동갱신만 끈 테스트는 결제수단 조회가 생겨 실패했다. 두 실패는 가드 제거 뒤 청구 경로로 진입했다는 증거다.

### AC 6 — 해지된 PAST_DUE는 스윕 청구 대상에서 빠진다

✅ 충족
- `PastDueSubscriptionCancelTest.java:319`는 실제 해지 서비스가 바꾼 행과 청구 예정일이 지난 갱신 대조군을 같은 실제 XML 쿼리에 넣고 대조군 ID만 조회되는지 확인한다. `:247`은 자동갱신이 꺼진 `PAST_DUE`도 제외되는지 확인한다.
- `RecurringBillingService.java:146`의 스윕이 사용하는 `MembershipSubscriptionQueryMapper.xml:62`에서 대상 상태, 자동갱신, 말일 해지 플래그와 청구 예정일을 검사한다.
- 변이에서 대상 상태·자동갱신·말일 해지 필터를 함께 제거하고 청구 예정일 조건은 유지했다. 실제 해지 테스트의 조회가 기대 `[3]`에서 `[2, 3]`으로, 기존 자동갱신 중단 테스트는 기대 `[4]`에서 `[4, 5]`로 바뀌어 둘 다 실패했다. 개별 필터를 하나씩 제거한 변이는 실행하지 않았다.

### AC 7 — 해지와 finishCharge가 경합해도 갱신된 종료일과 ACTIVE가 유지되고 autoRenew가 꺼진다

✅ 충족
- `PastDueSubscriptionCancelTest.java:404`는 실제 PostgreSQL에서 두 스레드로 `finishCharge` 트랜잭션의 커밋을 지연한다. 해지 요청의 행 잠금 대기를 확인하고 청구를 커밋한 뒤, HTTP 200과 DB의 `ACTIVE`, 연장된 종료일, `autoRenew=false`, `cancelAtPeriodEnd=true`, 결제 `SUCCEEDED`를 단언한다.
- `MembershipSubscriptionRepository.java:72`의 비관적 쓰기 락과 `MembershipCommandService.java:158` 이후 상태 분기가 최신 커밋을 기준으로 처리한다. 복원 후 재실행 XML은 `ACTIVE`, `endAt=2027-01-15T17:12:01`, `autoRenew=false`, 결제 `SUCCEEDED`, 갱신 유실 1회 중 0회, 2스레드, 274ms를 기록했다.
- 기존 Green 기록의 별도 락 제거 변이는 DB 대기 관찰 실패로 테스트가 실패했다. 그 변이는 이번에 재실행하지 않았다. 이번 NOWAIT 변이는 AC 8의 대기 단언에서 먼저 실패하므로 종료일 단언까지 실행되지 않았다.

### AC 8 — finishCharge가 락을 유지할 때 해지 요청은 대기 후 HTTP 200을 돌려준다

✅ 충족
- `PastDueSubscriptionCancelTest.java:434`에서 해지 요청이 먼저 끝나지 않고 차단 트랜잭션이 있는 `FOR UPDATE` 잠금 대기로 확인되는지 단언한다. 이어 상대 커밋 뒤 해지 HTTP 200을 확인한다. 락 대기 확인 쿼리는 `:468`에 있다.
- `MembershipCommandService.java:156`이 5초 상한을 설정하고 `MembershipSubscriptionRepository.java:72`는 대기형 쓰기 락을 사용한다.
- 이번 변이에서 해지 조회에 `jakarta.persistence.lock.timeout=0`을 넣었다. 해지 요청이 상대 커밋 전에 완료되어 `cancellation waits before renewal commits` 단언에서 실패했다. 테스트는 해당 변이의 HTTP 상태나 5초를 넘긴 별도 경합을 기록하지 않았다.

### AC 9 — PAST_DUE 전용 안내를 명시 문구로 한 통 보낸다

✅ 충족
- `PastDueSubscriptionCancelTest.java:334`는 복수의 `PAST_DUE` 행 해지 후 실제 알림 서비스가 만든 `SimpleMailMessage`를 캡처한다. 전송 호출 한 번, 지정 제목 및 본문 전체 일치, 플랜 변경 예약 초기화를 확인한다. 본문 전체 일치로 만료일까지 혜택 유지 문구가 들어가지 않음도 확인한다.
- `MembershipCommandService.java:184`의 전용 안내 호출은 행 순회 바깥에서 한 번 실행된다. `MembershipNotificationService.java:71`에서 지정 제목과 본문을 만든다.

### AC 10 — 만료된 배치 PAST_DUE의 멤버십 조회는 PAST_DUE를 반환한다

✅ 충족
- `PastDueSubscriptionCancelTest.java:363`에 실제 컨트롤러와 MyBatis를 거치는 HTTP 200 및 `$.status=PAST_DUE` 단언이 있다. `:390`에서 만료 1초 전·정각·1초 후에 같은 상태를 확인했다.
- `MembershipController.java:54`의 GET은 `MembershipReadService.java:42`를 통해 `MembershipQueryMapper.xml:19`를 호출한다. `:28`에서 `PAST_DUE`를 명시적으로 반환하고 `:37`에서 해당 행의 만료 필터를 완화한다.

### AC 11 — 관리 화면에 해지 전후 문구가 표시되고 해지 후 다시 시작하기가 표시되지 않는다

✅ 충족
- 수동 증거는 `docs/harness/scenarios/issue-272.md:94`의 절차와 `:144`의 Chrome 확인 기록이다. `9495f45`의 Chrome 캡처 네 장(`issue-272-batch-before.png`, `issue-272-batch-after.png`, `issue-272-webhook-before.png`, `issue-272-webhook-after.png`)을 열었다. 각 사례에서 해지 전 지정 안내와 결제 수단 변경·멤버십 해지 버튼이 보이며, 해지 후 지정 완료 문구와 새로 구독하기가 보인다. 만료일까지 혜택 유지 및 다시 시작하기는 두 완료 화면에 없다.
- `frontend/src/app/(main)/membership/manage/page.tsx:153`에서 승인된 현재 페이지 해지 이력을 저장한다. `:286`이 이력을 적용할 조건을 확인하고 `:452`와 `:541`에서 각각 완료·연체 화면을 표시한다.
- 이번 독립 검증에서는 캡처와 코드, 실행 기록을 대조했다. Chrome에서 직접 클릭하거나 격리 스택을 재실행한 것은 앞선 승인 게이트 기록이다.

### 요약

AC 11개 중 — ✅ 10 / ⚠️ 1 / ❌ 0. 기존 코드와 변이 원복 뒤 각각 테스트 66건 통과. 지정 범위의 동시 변이 실행은 선택한 5건이 모두 예상한 단언에서 실패했다.

### 갭이 있는 AC에 대한 추가 시나리오 제안

- [ ] [경계] `cancel` — 시작일이 지난 `ACTIVE` 구독은 만료 직전과 정확히 만료일 때 HTTP 200 및 말일 해지 예약을 반환하고, 만료 직후에는 HTTP 400을 반환하며 자동갱신과 안내 메일을 변경하지 않아야 한다.

### 가짜 테스트 목록

발견 없음.

### 실행한 명령 목록

1. `Get-Content -Raw -Encoding UTF8 C:\tdd-harness\agents\ac-verifier.md`, `Get-Content -Encoding UTF8`로 Codex 실행 절차와 공통 규칙을 읽고 `rg -n`으로 테스트 시나리오 스킬의 ② 문단을 확인했다.
2. `git status --short --branch`, `git diff --name-only main...HEAD`, `git rev-parse HEAD`로 대상 확인. 브랜치는 `fix/issue-272`이고 HEAD는 `57c0764`였다. `rg -n`과 `Get-Content -Encoding UTF8`로 시나리오의 AC 대조·Green 기록과 위 테스트 본문·구현을 확인했다. 이슈 본문은 받은 전문을 사용했다.
3. `.\gradlew.bat test --tests '*PastDueSubscriptionCancelTest' --tests '*MembershipCommandServiceTest' --tests '*RecurringBillingServiceTest' --console=plain`. 백엔드에서 Liberica 21과 Testcontainers로 실행. 종료 0, 클래스별 12·28·26건, 실패·오류·스킵 0건.
4. PowerShell에서 원본 3개 파일의 바이트를 보관하고 AC 5·6·8에 명시한 변이를 적용했다. `.\gradlew.bat test --tests '*RecurringBillingServiceTest.canceledPastDueSubscriptionIsSkipped' --tests '*RecurringBillingServiceTest.pastDueCanceledByUserIsSkipped' --tests '*PastDueSubscriptionCancelTest.sweepSkipsSubscriptionCanceledByUser' --tests '*PastDueSubscriptionCancelTest.sweepSkipsPastDueWithAutoRenewOff' --tests '*PastDueSubscriptionCancelTest.cancelWaitsForCommittedRenewal' --console=plain`. 종료 1, 5건 중 5건 실패. XML에서 각각의 실패 단언을 확인하고 `finally`에서 세 파일을 원래 바이트로 복원했다.
5. 3번과 같은 Gradle 명령 재실행. 종료 0, 66건 통과. `rg -n 'renewal race:'`로 복원 후 경합 결과를 읽었고 `git status --short`로 검증 기록을 쓰기 전 작업 트리에 변이 변경이 남지 않았음을 확인했다.
6. `Get-ChildItem`으로 브라우저 캡처 네 개를 찾고 이미지 보기 도구로 열어 전후 표시를 직접 대조했다.
7. `rg -n -i`로 두 해지 테스트의 기간 경계를 찾았다. `ACTIVE` 만료 경계 결과는 없었으며 `PAST_DUE` 정각 및 무구독 400은 확인했다. 처음 저장소·테스트 경로를 중괄호로 묶은 탐색 두 건은 PowerShell 구문 분석 오류가 났다. 개별 경로로 바꿔 다시 실행했다.

### AC 4 판단

기존 ACTIVE 구독의 말일 해지 예약과 안내 메일을 확인한 테스트를 수용했다. ACTIVE 만료 직전·정각·직후의 자동화 추가는 이 이슈 범위에서 제외했다. 해당 시점의 해지 동작은 자동화로 확인 안 함.


---

## 코드 리뷰

> `harness:code-reviewer` 출력 원문 (2026-12-15). 구현자는 고치지 않는다. 이견은 아래 `### 구현자 이견`에만 쓴다.

리뷰 대상은 `fix/issue-272`의 `57c0764c5f43ae54af10249560a47f43ffd466fc`다. 아래 Java 파일명은 `backend/src/main/java/com/ottproject/ottbackend`의 각 계층을 기준으로 읽는다.

### 범위 대조

- ✅ `POST /api/memberships/cancel`의 연체 해지와 기존 DTO 반환 — `backend/src/main/java/com/ottproject/ottbackend/service/MembershipCommandService.java`
- ✅ 구독 행을 기본 키 순서로 잠그는 대기형 조회 — `backend/src/main/java/com/ottproject/ottbackend/repository/MembershipSubscriptionRepository.java`
- ✅ 커밋 후 발송할 연체 해지 메일 — `backend/src/main/java/com/ottproject/ottbackend/service/MembershipNotificationService.java`
- ✅ `GET /api/users/me/membership`의 만료 연체 조회와 기존 응답 스키마 — `backend/src/main/resources/mappers/MembershipQueryMapper.xml`
- ✅ 관리 화면의 연체 문구와 승인된 현재 페이지의 해지 결과 추적 — `frontend/src/app/(main)/membership/manage/page.tsx`
- ✅ 처음 두 재현 단언 및 스윕 단언 보존과 신규 단언 추가 — `backend/src/test/java/com/ottproject/ottbackend/service/PastDueSubscriptionCancelTest.java`
- ✅ 기존 단언 보존, 저장소 조회 스텁과 표시명 변경 — `backend/src/test/java/com/ottproject/ottbackend/service/MembershipCommandServiceTest.java`
- ✅ 기존 단언 보존과 메서드 추가 — `backend/src/test/java/com/ottproject/ottbackend/service/RecurringBillingServiceTest.java`
- ✅ 별도 승인된 시나리오 문서 한 파일 — `docs/harness/scenarios/issue-272.md`
- ❌ 목록 밖: 수동 TDD 루프 설정 추가(별도 선행 셋업 커밋 `b2ab4f5`) — `.claude/harness.json`

목록에 있으나 바뀌지 않음:
- 조건부 변경 대상으로 명시된 `MembershipSubscription.java`는 기존 전이를 재사용했다.

로컬 `main` (`768098f`)은 브랜치의 공통 조상이다. `main...HEAD`는 75개 파일이며 `main...f5eae8c`의 66개 파일은 #244–#266 등의 선행 이력에 속한다. 운영 리뷰는 `f5eae8c...HEAD`의 10개 파일에서 이슈의 운영 변경 5개를 대상으로 했다. `6306669`는 이슈의 재현 커밋이고 `b2ab4f5`는 하네스 셋업 커밋이다. 선행 PR 이력은 운영 리뷰 및 이슈 범위 ❌ 집계에서 제외했다. 이슈 경계 이후의 저장 구조 변경과 새 엔드포인트는 발견되지 않았다.

### 🔴 1 — 해지가 커밋된 뒤 스윕에서 새 청구를 시작한다

- 위치: `RecurringBillingService.java:145`, `RecurringBillingService.java:269`, `RecurringBillingService.java:284`, `RecurringBillingService.java:368`, `MembershipCommandService.java:165`
- 상황: 카드가 등록된 연체 구독을 스윕이 대상 목록에 넣은 뒤 해당 건의 청구 계획을 만들기 전에 사용자가 해지하고 커밋한다. 스윕은 다음 순회에서 이미 `CANCELED / autoRenew=false`로 커밋된 행에 대해 새 결제 기록을 만들고 PG를 호출할 수 있다.
- 근거: `MembershipSubscriptionQueryMapper.xml:67`의 자동갱신 조건은 처음 뽑은 목록에만 적용된다. 배치는 대상 ID를 `prepareSweep`에 넘기고, 이 메서드는 행 존재 여부만 확인한다. 이후 `planFor`는 해지에서 보존된 주기 앵커와 결제수단으로 청구 계획을 만든다. 해당 주문번호가 아직 쓰이지 않았다면 유니크 키도 호출을 막지 않는다. 이 순서에서는 해지 시점에 청구 계획과 PG 호출이 모두 시작 전이다.
- 제안 시나리오: - [ ] [예외] `runRecurringBilling` — should skip the payment gateway when a latch pauses the sweep after target selection until cancellation commits

### 🔴 2 — 해지 전에 시작한 청구가 거절되면 해지 상태가 연체로 돌아간다

- 위치: `MembershipCommandService.java:165`, `RecurringBillingService.java:248`, `RecurringBillingService.java:433`, `MembershipSubscription.java:210`
- 상황: 첫 재시도 PG 호출이 끝나기 전에 사용자가 해지하여 `CANCELED / autoRenew=false`를 커밋한다. PG가 거절을 반환하면 `finishCharge`가 해지한 행을 `PAST_DUE / autoRenew=false`로 되돌리고 재시도 메시지를 예약한다. 다음 재시도의 실제 청구는 가드가 차단하지만 관리 화면에는 재시도 안내가 다시 나타날 수 있다. 사용자가 새로 결제하면 `subscribe`가 최신 연체 행을 재사용해 자동갱신이 꺼진 구독을 만든다.
- 근거: `finishCharge`는 잠금 후 확정 거절을 무조건 `recordDeclinedCharge`에 넘긴다. 이 전이는 현재 상태를 확인하지 않고 `PAST_DUE`와 재시도 횟수를 기록한다. `MembershipCommandService.java:90`의 재구독 경로와 `MembershipSubscription.java:177`의 복구 전이는 자동갱신을 보존한다. 이슈에서 수용한 청구 도중 해지는 성공한 결제에 기간을 지급하는 경우를 포함한다. 확정 거절에서는 지급할 기간이 없다.
- 제안 시나리오: - [ ] [예외] `finishCharge` — should keep the subscription canceled and schedule no retry when a latch releases a declined charge result after user cancellation commits

### 🔴 3 — 해지 전에 시작한 청구가 성공하면 동작하지 않는 재시작 버튼이 나타난다

- 위치: `MembershipSubscription.java:177`, `MembershipSubscription.java:266`, `MembershipCommandService.java:225`, `frontend/src/app/(main)/membership/manage/page.tsx:504`
- 상황: 원래 `cancelAtPeriodEnd=false`였던 연체 행의 PG 호출이 해지 커밋 뒤 성공한다. 지급된 기간과 `ACTIVE / autoRenew=false`는 허용한 결과다. 최신 조회가 반영되면 관리 화면이 이를 말일 해지 예약으로 표시하고, 표시된 정기결제 다시 시작을 누르면 400을 반환한다.
- 근거: 즉시 해지는 `autoRenew`를 끄고 `cancelAtPeriodEnd`를 보존한다. 성공 확정도 그 플래그를 보존한다. 관리 화면은 `ACTIVE`와 `autoRenew=false`만으로 재시작 버튼을 표시하지만 `resume`은 `cancelAtPeriodEnd=true`를 요구한다. 결제 성공과 기간 지급을 그대로 허용해도 관리 화면의 버튼과 서버의 처리 조건은 일치해야 한다.
- 제안 시나리오: - [ ] [예외] `MembershipManagePage` — should omit the unavailable resume action when a latch releases a successful retry after immediate cancellation and the page reads the renewed membership

### 🔴 4 — 유효기간이 남은 환불 구독이 연체 구독을 가려 관리 화면에서 해지할 수 없다

- 위치: `backend/src/main/resources/mappers/MembershipQueryMapper.xml:38`, `frontend/src/app/(main)/membership/manage/page.tsx:352`, `frontend/src/app/(main)/membership/manage/page.tsx:413`
- 상황: 구독이 겹친 사용자의 오래된 행은 만료 후 `PAST_DUE / autoRenew=true`이고, 더 최근 행은 기간 종료 전에 환불해 `CANCELED / autoRenew=false`다. 조회는 후자를 반환하고 관리 페이지가 환불 또는 해지 완료 화면에서 끝난다. 사용자는 남은 연체 행의 재시도 안내와 해지 버튼을 볼 수 없고 그 행은 계속 자동 청구 대상이 된다.
- 근거: 매퍼의 정렬은 기간이 남은 모든 상태를 만료 연체 행보다 우선한다. 즉시 해지는 `endAt`을 유지하고 환불 경로는 유효한 `ACTIVE` 행 한 개에만 적용한다(`AdminSubscriptionService.java:54`, `:60`). 관리 화면의 두 `CANCELED` 분기는 실제 해지 버튼(`page.tsx:735`)에 도달하기 전에 반환한다.
- 제안 시나리오: - [ ] [예외] `findMyMembership` — should expose the expired past-due subscription when a refunded unexpired row would otherwise hide the only remaining automatic charge

### 검토 근거

- `cancel`은 행을 읽기 전 같은 트랜잭션의 `lock_timeout`을 5초로 설정하고 기본 키 오름차순의 비관적 쓰기 락을 쓴다. 상대가 연장을 먼저 커밋하면 최신 `ACTIVE`와 연장 기간을 읽어 말일 해지를 예약한다. 기존 `ACTIVE` 유효기간 비교는 시작일·종료일을 모두 포함하고 시각은 잠금을 얻은 뒤 읽는다.
- 명시적 해지 상태 갱신과 멱등 키 기록은 같은 트랜잭션에 있다. SMTP 호출은 커밋 뒤 실행되고, 연체 전용 메일은 행을 순회한 뒤 요청당 한 통 등록된다. 잠금의 순서와 대기 상한, 메일 실행 시점은 ARCHITECTURE 4·9절과 맞는다. ADR 0004의 RabbitMQ 재시도와 ADR 0007의 ShedLock 스케줄러 구성을 유지한다.
- `mypage`, `membership`, `guide`, `player`의 혜택 분기는 `ACTIVE`를 요구한다. 플레이어는 만료 시각도 확인한다. `PAST_DUE` 응답 자체가 재생 자격을 부여하는 경로는 발견되지 않았다.

### 요약

🔴 4 / 🟡 0 / ⚪ 0 · 범위 ❌ 1

### 판단하지 않은 것

- 기존 `ACTIVE`의 말일 예약과 안내 메일 검증은 사용자가 수용했다. 만료 직전·정각·직후 해지의 자동화는 승인 범위 밖이며 이번 리뷰에서 실행 확인하지 않았다.
- 새로고침·재방문·다른 기기의 연체 해지 사유 추적은 승인된 프론트 방식의 범위 밖이다.
- 이미 계획된 청구 차단과 자동 환불, 체크아웃 및 다른 쓰기 경로의 락 변경은 이번 범위 밖이다. 발견 1의 청구 계획은 해지 커밋 후 처음 시작하고, 발견 2와 3은 기존 청구 결과의 상태·표시 처리다.
- 테스트와 브라우저 재실행은 하지 않았다. 결함 판정은 코드에서 확인 가능한 분기와 실행 순서를 바탕으로 했다.

### 실행한 명령 목록

1. `Get-Content -Raw -Encoding UTF8 C:\tdd-harness\agents\code-reviewer.md` 및 `Get-Content -Encoding UTF8 .claude/harness.json`, `C:\dev-standards\templates\CLAUDE-common.md`를 읽었다. 프롬프트에서 받지 않은 소스 범위와 conventions 키를 확인했다.
2. `git status --short --branch`, `git rev-parse HEAD main`, `git merge-base main HEAD`, `git merge-base --is-ancestor f5eae8c HEAD`, `git show -s --format='%h %s'`와 `git log --oneline`을 실행해 대상과 선행 이력을 확인했다.
3. `git diff main...HEAD --stat`, `git diff main HEAD --stat`, `git diff f5eae8c...HEAD --stat`, `git diff --shortstat main...f5eae8c`, `git diff --name-status main...f5eae8c`, `git diff --name-status f5eae8c...HEAD`를 실행했다. 합산 출력이 잘려 변경 경계별로 다시 조회했다.
4. `rg -n '^## '`로 시나리오·규칙·ADR 절을 찾고 `Get-Content -Encoding UTF8`로 시그니처, 놓치기 쉬운 위험, ARCHITECTURE 1–7·9절의 관련 규칙, ADR 0004·0007의 결정 절을 읽었다. `git diff -- docs/harness/scenarios/issue-272.md`와 `rg -n '승인|현재 페이지'`로 현재 문서의 승인 기록을 확인했다.
5. `git diff --unified=5 f5eae8c...HEAD -- <파일>`과 프론트의 `--unified=4`로 운영 코드 다섯 파일을 대조했다. `rg -n`과 `Get-Content -Encoding UTF8`로 호출 경로, 엔티티 전이, PostgreSQL 잠금 설정, 스윕 매퍼, 메일 커밋 콜백과 프론트 상태 분기를 확인했다.
6. `git diff --diff-filter=M -U1 f5eae8c...HEAD -- backend/src/test`와 `git diff -w --unified=2 6306669..HEAD -- backend/src/test/java/com/ottproject/ottbackend/service/PastDueSubscriptionCancelTest.java`로 기존 단언과 테스트 스텁 변경을 확인했다. `git diff --check f5eae8c...HEAD`는 출력 없이 종료했다.
7. PowerShell에서 이 절을 추가하고 `rg -n` 및 `git status --short`로 기존 AC 검증 절 보존과 변경 파일을 확인했다.

### 1차 코드 리뷰 수정과 검증

- Red (`60fe9da`)에서 결제·해지 관련 두 클래스 42건 중 새 테스트 4건이 실패했다. 스윕은 이미 해지된 구독의 결제수단을 조회했고, 거절 확정은 해지 상태를 바꿨으며, 성공 확정은 말일 해지를 예약하지 않았다. 혼합 행 조회는 만료되지 않은 환불 구독을 선택했다.
- Green (`51c118a`)에서 스윕은 다시 읽은 상태와 갱신·해지 플래그를 검사한다. 진행 중 청구의 거절 확정은 자동갱신이 꺼진 구독에 던닝을 적용하지 않는다. 성공 및 대사 확정은 이용 기간을 연장하고 기존 자동갱신 중단을 말일 해지 예약에 반영한다. 상태 조회는 유효한 ACTIVE, PAST_DUE, 그 밖의 행 순서로 선택한다.
- `gradlew.bat spotlessCheck test` 통과. JUnit XML 기준 120개 클래스, 616건 통과, 실패·오류·스킵 0건. 기존 단언 그대로 실행했다. 새 브라우저 실행은 확인 안 함.


### 수정분 독립 코드 리뷰

> `harness:code-reviewer` 수정분 검토 원문 (2026-12-15).

검토 범위는 `fix/issue-272`의 `57c0764..51c118a`다. Red는 `60fe9da`, Green은 `51c118a`다. 로컬 `main`은 `768098f`, 이슈의 선행 경계는 `f5eae8c`다.

#### 범위 대조

- ✅ 스윕 재조회 가드, 해지 뒤 거절 결과의 상태 보존, 성공 또는 대사의 말일 해지 예약 — `backend/src/main/java/com/ottproject/ottbackend/service/RecurringBillingService.java`
- ✅ 멤버십 단건 조회의 상태별 우선순위 변경과 기존 응답 스키마 유지 — `backend/src/main/resources/mappers/MembershipQueryMapper.xml`
- ✅ 혼합 구독의 조회 우선순위 회귀 테스트 1개 추가, 기존 단언 보존 — `backend/src/test/java/com/ottproject/ottbackend/service/PastDueSubscriptionCancelTest.java`
- ✅ 스윕 및 청구 확정 회귀 테스트 3개 추가, 기존 단언 보존 — `backend/src/test/java/com/ottproject/ottbackend/service/RecurringBillingServiceTest.java`
- ✅ 앞선 범위 판정 이후 사용자가 PR 포함을 승인한 별도 셋업 커밋 `b2ab4f5` — `.claude/harness.json`

수정분은 운영 코드 두 파일과 테스트 두 파일이다. 저장 구조, 엔드포인트, 응답 스키마, 프론트 코드, 잠금 방식은 기존 구성을 유지한다. 시나리오 문서 한 파일은 앞선 승인 범위에 있다.

#### 1차 발견 네 건 재대조

1. 스윕이 대상 목록을 고른 뒤 해지가 먼저 커밋하면 `prepareSweep`의 재조회가 최신 상태, 자동갱신, 말일 해지 플래그를 검사하고 결제수단 조회 전에 반환한다(`RecurringBillingService.java:284–301`). 가드를 지난 청구 계획은 사용자가 수용한 진행 중 청구다.
2. `finishCharge`의 잠금 조회에서 `autoRenew=false`를 읽으면 거절 확정 분기가 구독 상태, 재시도 횟수, 다음 결제일을 건드리기 전에 반환한다(`RecurringBillingService.java:248–260`, `:439–455`). PG가 명시적으로 거절한 결제 시도는 기존 `attemptCharge`에서 실패 처리된다(`:395`).
3. 정상 성공과 대사는 같은 `extendAfterSuccess`를 사용한다(`RecurringBillingService.java:437`, `:517`). 해지 후 이미 낸 기간은 지급하고 자동갱신이 꺼진 행에 말일 해지 플래그를 세운다(`:465–472`). `resume`의 기존 조건(`MembershipCommandService.java:225`)과 기존 관리 화면의 버튼이 이 상태에서 일치한다.
4. 만료된 `PAST_DUE`와 기간이 남은 환불 `CANCELED`가 공존하면 새 정렬이 `PAST_DUE`를 먼저 고르므로 최초 리뷰의 사례를 해결한다(`MembershipQueryMapper.xml:37–44`). 말일 해지 정각에 대해서는 아래의 새 발견이 있다.

#### 🔴 1 — 말일 해지 정각에 종료된 행이 아직 재시도 중인 구독을 가린다

- 위치: `backend/src/main/resources/mappers/MembershipQueryMapper.xml:28`, `:38–43`, `frontend/src/app/(main)/membership/manage/page.tsx:352`, `:413`
- 상황: 구독이 겹친 사용자의 오래된 행은 `ACTIVE / autoRenew=false / cancelAtPeriodEnd=true`이고, 더 최근 행은 아직 기간 안에 있는 `PAST_DUE / autoRenew=true`다. 앞 행의 종료 시각과 조회 기준 시각이 같으면 `GET /api/users/me/membership`가 `CANCELED`를 반환한다. 이 응답으로 연 관리 화면은 종료 분기를 표시하고, 실제로 재시도 중인 연체 구독의 안내와 해지 버튼을 숨긴다. 발생 창은 정각의 DB 비교에 한정되지만 화면은 새 조회 전까지 그 응답을 사용한다.
- 근거: `end_at >= now`가 말일 해지 정각의 행을 남기고, 응답용 `CASE`는 `end_at <= now`에서 그 행을 `CANCELED`로 바꾼다. 새 정렬은 그 행을 저장된 `ACTIVE`로 분류해 `PAST_DUE`보다 먼저 고른다. 직전 코드는 이 두 행을 같은 정렬 그룹에 두고 더 최근에 시작한 연체 행을 골랐다. 이 입력은 예전 해지 경로에서 연체 행을 건너뛰고 유효한 활성 행을 예약했거나, 결제 취소 웹훅이 유효한 활성 행만 골라 예약한 계정에 생길 수 있다(`PaymentCommandService.java:726–731`).
- 제안 시나리오: - [ ] [경계] `findMyMembership` — should select the newer past-due subscription when the fixed query clock reaches the exact period-end timestamp of an older scheduled cancellation

#### 요약

🔴 1 / 🟡 0 / ⚪ 0 · 범위 ❌ 0

#### 판단하지 않은 것

- 승인된 청구 계획 수립 이후의 PG 경쟁 구간과 AC 4의 `ACTIVE` 해지 API 만료 직전·정각·직후 자동화는 사용자 결정에 따랐다. 새 발견의 대상은 혼합 행의 `GET` 정렬이다.
- 테스트와 브라우저는 재실행하지 않았다. 616건 통과는 수정 단계에 기록된 결과이며, 이번 판정은 정적 대조를 근거로 한다.

#### 실행한 명령 목록

1. `Get-Content -Raw -Encoding UTF8 C:\tdd-harness\agents\code-reviewer.md`로 리뷰 범위와 출력 규칙을 읽었다. 앞선 리뷰의 설정과 ADR 확인 결과를 사용했다.
2. `git status --short --branch`, `git rev-parse HEAD main`, `git log --oneline -4`, `git diff --stat`, `git diff --name-status`, `git diff --shortstat`로 수정 범위 `57c0764..51c118a`와 로컬 `main` 및 `f5eae8c` 기준 차이를 확인했다.
3. `rg -n '^#{2,3} '` 및 `Get-Content -Encoding UTF8`로 시나리오 문서의 범위·위험·수정 검증 기록을 확인했다.
4. `git diff --unified=10 57c0764..51c118a`로 `RecurringBillingService.java`, `--unified=14`로 `MembershipQueryMapper.xml`을 조회했다. `rg -n`과 `Get-Content -Encoding UTF8`로 거절의 결제 상태 확정, 대사의 잠금 조회, 기존 웹훅의 말일 해지, 조회 정렬과 프론트 분기를 대조했다.
5. `git diff --diff-filter=M 57c0764..51c118a -- backend/src/test`, `git diff --numstat 57c0764..51c118a -- backend/src/test`, `git diff --name-only 57c0764..60fe9da`, `git diff 60fe9da..51c118a --name-status`로 테스트 추가만 있고 Green의 테스트 변경은 없음을 확인했다. `git diff --check 57c0764..51c118a`는 출력 없이 종료했다.
6. `git show -s --format='%h %s' f5eae8c b2ab4f5`로 선행 이력의 경계와 셋업 커밋을 확인했다. PowerShell로 이 절을 추가한 뒤 `rg -n`, `git status --short`, 문서의 `git diff --check`로 기록과 수정 파일을 확인했다.

### 말일 해지 정각의 조회 수정

- Red (`4735cdb`)에서 실제 PostgreSQL 매퍼 테스트 14건 중 추가한 1건이 실패했다. 말일 해지 예약의 종료 시각에 `PAST_DUE` 대신 `CANCELED`가 반환됐다.
- Green (`20a0db0`)에서 정렬의 ACTIVE 우선순위 조건을 응답 상태가 ACTIVE인 경우로 제한했다. SQL `IS NOT TRUE`로 종료일이 NULL일 때에도 기존 SELECT의 CASE 처리와 정렬이 일치한다.
- 새 테스트 한 줄의 포맷을 맞춘 뒤 `gradlew.bat spotlessCheck test` 통과. 기존 테스트 단언 유지. JUnit XML 기준 120개 클래스, 617건 통과, 실패·오류·스킵 0건. 별도 코드 재리뷰와 브라우저 재실행은 확인 안 함.

## 리팩터

이슈의 운영 변경 6개 파일을 대상으로 중복, 네이밍, 단일 책임, 복잡도, 프로젝트 컨벤션과 ADR 0004·0007을 대조했다. 별도 구조 변경 대상은 0건이다. 기준선은 최종 변경 뒤 `spotlessCheck test` 617건 통과다.

## 보안 점검

- 🔴 즉시 수정 0건. 백엔드 `compileJava compileTestJava` 및 프론트 `tsc --noEmit` 통과. 해지·상태 조회의 사용자 ID는 세션에서 얻으며 JPQL과 MyBatis의 사용자 및 시간 조건은 바인딩된다. 변경 줄에 시크릿 의심 문자열, 공개 환경변수, 로그 추가가 없었다. `.env` 변경 없음. Gitleaks가 이슈 이력 12커밋에서 비밀값 노출 0건을 보고했다.
- 🟡 권장 수정 0건. 이번 이슈에서 추가된 보안 위험 없음.
- ⚪ 4건. `npm audit --audit-level=high`는 종료 코드 1을 반환했다. 패키지 2개가 보고됐다. `cross-spawn` 7.0.6은 ESLint CLI 경로이며, `minimatch` 11.0.9는 TypeScript ESLint 파서 경로다. 잠금 파일에서 둘 다 `dev=true`이고 `npm ls --omit=dev` 결과에도 두 패키지가 없었다. [cross-spawn 권고](https://github.com/advisories/GHSA-w3gc-668g-rf8f), [minimatch 권고](https://github.com/advisories/GHSA-3924-r96c-gp9w).
- 백엔드 Trivy 예외 2건(CVE-2026-47884, CVE-2026-47890)은 2027-05-20까지 유효하다. 기존 예외의 SSE·뷰 프래그먼트·XSLT 뷰 미사용을 지키는 `UnpatchedSpringFeatureGuardTest`가 통과했다. 규정된 프론트 감사와 정적 검토를 수행했고 백엔드 이미지 스캔은 확인 안 함. 의존성·예외 대장 변경은 없었다.

- 최종 검증에서 백엔드 `gradlew.bat build`와 잠금 버전을 설치한 격리 프론트의 `npm run lint`, `npx tsc --noEmit`, `npm run build`가 통과했다. 프론트 린트는 오류 0건, 경고 113건이다. 백엔드 JUnit XML은 617건 통과를 기록했다.
- SpotBugs는 `org.jetbrains.annotations.Nullable` 누락으로 종료 코드 3을 냈으며 Gradle 설정에 따라 빌드는 성공했다. XML 리포트의 CI 보안 게이트 조건을 PowerShell로 대조했다. 분석 입력 457개, SECURITY 0건, 전체 지적 32건으로 상한 37건 이하다. 로컬 Git Bash에서는 CI 스크립트를 실행하지 못했다.
- `yellow-decisions.mjs 272` 통과. 코드 리뷰와 보안 점검의 🟡 모두 0건.

전체 검증: `{verify}` 통과, 코드 지문 `09522817369e4f25e3bc7685d8f083504bf09fa4`
