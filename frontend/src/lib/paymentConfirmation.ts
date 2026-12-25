import { getErrorMessage, getErrorStatus } from "@/lib/errorMessage";

// 결제창 성공 콜백 뒤 "결제가 실제로 확정됐는가"를 판정한다(#192).
//
// 왜 응답 코드로 나누지 않는가
// - 서버의 확정 API 는 PG 재검증이 통과하지 않으면 400 을 낸다. 그런데 그 400 에는 금액·주문번호 불일치처럼
//   다시는 확정되지 않을 건과, PG 조회 장애나 결제 직후라 아직 paid 가 아닌 것처럼 웹훅·대사(10분 주기)가
//   곧 확정할 건이 섞여 있다. 코드만 보고 실패로 보여주면 곧 확정될 결제를 실패로 안내하고,
//   예전처럼 전부 성공으로 보여주면 확정되지 않은 결제에 "결제 완료"를 안내한다.
// - 그래서 판단 기준을 서버의 결제 상태 하나로 둔다. 모바일 리다이렉트 경로(membership/success)도 같은 원칙이다.
// - 예외는 409 다. 다른 멤버십을 이용 중이라 반영하지 않고 전액 환불하는 결제라는 뜻으로만 온다. 이런 결제도 환불이
//   끝날 때까지 결제 상태는 SUCCEEDED 라, 상태 조회만으로 성공이라고 판단하지 않고 확정 API 를 다시 불러 가린다.

export type ConfirmOutcome =
  | { status: "SUCCEEDED" | "FAILED" | "PENDING" }
  | { status: "NOT_APPLIED"; message: string };

export const PAYMENT_PENDING_MESSAGE =
  "결제 확인이 늦어지고 있습니다. 확인되면 멤버십이 자동으로 시작되니 다시 결제하지 마세요. 10분이 지나도 시작되지 않으면 고객센터로 문의해 주세요.";
export const PRORATION_PENDING_MESSAGE =
  "결제 확인이 늦어지고 있습니다. 확인되면 플랜이 자동으로 올라가니 다시 결제하지 마세요. 10분이 지나도 올라가지 않으면 고객센터로 문의해 주세요.";

/**
 * @param confirm 확정 API 호출. 이미 확정된 결제에 다시 불러도 같은 결과를 준다.
 * @param readStatus 서버의 결제 상태 조회(PENDING/SUCCEEDED/FAILED/CANCELED/REFUNDED)
 * @returns SUCCEEDED 일 때만 멤버십이 시작된 것이다. PENDING 은 아직 모른다는 뜻이지 실패가 아니다.
 *   NOT_APPLIED 는 멤버십에 반영하지 않고 전액 환불하는 결제다(환불이 이미 끝났다는 뜻은 아니다).
 */
export async function resolveConfirmOutcome(
  confirm: () => Promise<{ status: string }>,
  readStatus: () => Promise<string>,
  { attempts = 5, intervalMs = 2000 } = {},
): Promise<ConfirmOutcome> {
  const tryConfirm = async (): Promise<ConfirmOutcome | null> => {
    try {
      const { status } = await confirm();
      return status === "SUCCEEDED" ? { status } : null;
    } catch (err) {
      if (getErrorStatus(err) !== 409) return null; // 응답 코드로 판정하지 않는다(위 주석)
      return {
        status: "NOT_APPLIED",
        message:
          getErrorMessage(err) ||
          "이번 결제는 멤버십에 반영되지 않았습니다. 결제 금액은 전액 환불됩니다.",
      };
    }
  };

  const confirmed = await tryConfirm();
  if (confirmed) return confirmed;
  // 웹훅이 먼저 확정했을 수도 있으니 상태를 몇 번 확인한다.
  for (let i = 0; i < attempts; i++) {
    try {
      const status = await readStatus();
      if (status === "SUCCEEDED" || status === "REFUNDED") {
        const settled = await tryConfirm();
        if (settled) return settled;
      }
      if (["FAILED", "CANCELED", "REFUNDED"].includes(status)) {
        return { status: "FAILED" };
      }
    } catch {
      // 상태 조회 실패는 판정 근거가 아니다. 다음 시도로 넘어간다.
    }
    if (i < attempts - 1) {
      await new Promise((resolve) => setTimeout(resolve, intervalMs));
    }
  }
  return { status: "PENDING" };
}

/**
 * 차액 결제가 플랜에 반영됐는지 판정한다.
 * - 일반 결제와 달리 결제 상태 SUCCEEDED 가 플랜 변경을 뜻하지 않는다. 반영하지 못해 환불할 차액도 환불이 끝날
 *   때까지 SUCCEEDED 다. 그래서 결과는 확정 API 의 응답으로만 정하고, 상태는 다시 물어볼 때를 아는 데만 쓴다.
 * @param confirm 차액 확정 API 호출. success=false 는 플랜에 반영하지 않고 전액 환불한다는 뜻이다.
 *   이미 처리된 결제에 다시 불러도 실제 결과를 준다.
 * @param readStatus 서버의 결제 상태 조회
 */
export async function resolveProrationOutcome(
  confirm: () => Promise<{ success: boolean; errorMessage?: string }>,
  readStatus: () => Promise<string>,
  { attempts = 5, intervalMs = 2000 } = {},
): Promise<ConfirmOutcome> {
  let rejected = false;
  const tryConfirm = async (): Promise<ConfirmOutcome | null> => {
    try {
      const { success, errorMessage } = await confirm();
      if (success) return { status: "SUCCEEDED" };
      return {
        status: "NOT_APPLIED",
        message:
          errorMessage ||
          "이번 차액은 플랜에 반영되지 않았습니다. 결제 금액은 전액 환불됩니다.",
      };
    } catch (err) {
      const code = getErrorStatus(err);
      rejected = code !== undefined && code < 500;
      return null;
    }
  };

  const confirmed = await tryConfirm();
  if (confirmed) return confirmed;
  for (let i = 0; i < attempts; i++) {
    try {
      const status = await readStatus();
      if (status !== "PENDING") {
        const settled = await tryConfirm();
        if (settled) return settled;
        // 응답을 못 받은 것이면 뒤늦게 승인돼 환불하는 결제일 수 있어 실패로 정하지 않고 다시 묻는다.
        if (rejected && ["FAILED", "CANCELED", "REFUNDED"].includes(status)) {
          return { status: "FAILED" };
        }
      }
    } catch {
      // 상태 조회 실패는 판정 근거가 아니다. 다음 시도로 넘어간다.
    }
    if (i < attempts - 1) {
      await new Promise((resolve) => setTimeout(resolve, intervalMs));
    }
  }
  return { status: "PENDING" };
}
