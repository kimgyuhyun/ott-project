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
