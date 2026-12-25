import { expect, test, type Page } from "@playwright/test";

/**
 * 플랜 업그레이드 차액 결제의 금액 표시와 결과 안내.
 *
 * API 와 결제창을 가짜로 바꿔 화면의 판정만 본다. 확정 응답이 끊기거나 차액이 환불되는 상황은 실제 스택에서
 * 만들 수 없고, 여기서 안내가 틀리면 이미 돈을 낸 사용자가 다시 결제한다. 서버 규칙은 백엔드 테스트가 본다.
 */
type Reply = "drop" | { status?: number; json: unknown };

const applied: Reply = { json: { success: true, paymentId: 7 } };
const refunded: Reply = {
  json: {
    success: false,
    paymentId: 7,
    errorMessage: "이미 이용 중인 플랜이라 방금 결제한 차액은 전액 환불됩니다.",
  },
};
const notVerified: Reply = {
  status: 400,
  json: { code: "ERROR", message: "결제 검증에 실패했습니다." },
};
const upgraded = "플랜 업그레이드가 완료되었습니다.";

/** complete·status 는 호출마다 차례로 줄 응답이다(마지막 값을 반복한다) */
async function setup(
  page: Page,
  {
    quote = { json: { amount: 1660 } } as Reply,
    complete = [applied] as Reply[],
    status = ["SUCCEEDED"],
  } = {},
) {
  const calls = { checkout: 0, complete: 0, status: 0 };
  const at = <T>(list: T[], i: number) => list[Math.min(i, list.length - 1)];
  // 결제창은 window.finishPayment() 를 부를 때까지 열려 있다.
  await page.addInitScript(() => {
    const w = window as unknown as Record<string, unknown>;
    w.IMP = {
      init() {},
      request_pay(
        data: { merchant_uid: string },
        done: (response: unknown) => void,
      ) {
        w.finishPayment = () =>
          done({
            success: true,
            imp_uid: "imp_1",
            merchant_uid: data.merchant_uid,
          });
      },
    };
  });
  await page.route("**/api/**", (route) => {
    const path = new URL(route.request().url()).pathname;
    const reply = (r: Reply) =>
      r === "drop" ? route.abort() : route.fulfill(r);
    if (path === "/api/users/me/profile")
      return reply({ json: { id: 1, email: "u@e2e.local", username: "u" } });
    if (path === "/api/memberships/plans")
      return reply({
        json: [
          {
            id: 1,
            code: "BASIC_MONTHLY",
            name: "Basic Monthly",
            monthlyPrice: 9900,
          },
          {
            id: 2,
            code: "PREMIUM_MONTHLY",
            name: "Premium Monthly",
            monthlyPrice: 14900,
          },
        ],
      });
    if (path === "/api/users/me/membership")
      return reply({
        json: {
          planCode: "BASIC_MONTHLY",
          planName: "Basic Monthly",
          status: "ACTIVE",
          autoRenew: true,
          endAt: "2099-01-01T00:00:00",
          nextBillingAt: "2099-01-01T00:00:00",
        },
      });
    if (path === "/api/payments/proration/calculate") return reply(quote);
    if (path === "/api/payments/proration") {
      calls.checkout++;
      return reply({
        json: {
          paymentId: 7,
          providerSessionId: "proration_1",
          amount: 1660,
        },
      });
    }
    if (path === "/api/payments/proration/7/complete")
      return reply(at(complete, calls.complete++));
    if (path === "/api/payments/7/status")
      return reply({
        json: { paymentId: 7, status: at(status, calls.status++) },
      });
    return reply({ json: [] });
  });
  return calls;
}

async function openUpgrade(page: Page) {
  await page.goto("/membership/guide");
  await page.getByRole("heading", { name: "프리미엄", exact: true }).click();
  await page.getByRole("button", { name: "멤버십 변경하기" }).click();
  await page.getByRole("button", { name: "변경하기", exact: true }).click();
}

async function openPaymentWindow(page: Page) {
  await openUpgrade(page);
  await page.getByLabel("플랜 업그레이드 차액 결제에 동의합니다.").check();
  await page.getByRole("button", { name: "차액 1,660원 결제하기" }).click();
  await page.waitForFunction(() => "finishPayment" in window);
}

const finishPayment = (page: Page) =>
  page.evaluate(() =>
    (window as unknown as { finishPayment: () => void }).finishPayment(),
  );

test.describe("차액 결제", () => {
  test("결제창이 떠 있는 동안 다시 누를 수 없고, 끝나면 업그레이드 완료를 알린다", async ({
    page,
  }) => {
    const calls = await setup(page);
    await openPaymentWindow(page);
    await expect(
      page.getByRole("button", { name: "차액 결제 처리 중..." }),
    ).toBeDisabled();

    await finishPayment(page);
    await expect(page.getByText(upgraded)).toBeVisible();
    expect(calls).toEqual({ checkout: 1, complete: 1, status: 0 });
  });

  test("차액 결제를 할 수 없으면 결제 버튼 대신 이유를 보인다", async ({
    page,
  }) => {
    const reason = "남은 이용 기간이 하루가 되지 않아 결제할 차액이 없습니다.";
    await setup(page, {
      quote: { status: 400, json: { code: "ERROR", message: reason } },
    });
    await openUpgrade(page);
    await expect(page.getByText(reason)).toBeVisible();
    await expect(page.getByRole("button", { name: /결제하기/ })).toHaveCount(0);
  });

  test("확정 응답이 끊겨도 서버가 반영한 결제면 업그레이드 완료를 알린다", async ({
    page,
  }) => {
    await setup(page, { complete: ["drop", "drop", applied] });
    await openPaymentWindow(page);
    await finishPayment(page);
    await expect(page.getByText(upgraded)).toBeVisible();
  });

  test("확정 응답이 끊긴 결제가 환불되는 결제면 환불된다고 알린다", async ({
    page,
  }) => {
    await setup(page, { complete: ["drop", "drop", refunded] });
    await openPaymentWindow(page);
    await finishPayment(page);
    await expect(page.getByText("플랜에 반영되지 않은 결제")).toBeVisible();
    await expect(page.getByText(/전액 환불됩니다/)).toBeVisible();
    await expect(page.getByText(upgraded)).toHaveCount(0);
  });

  test("아직 확인되지 않으면 모달을 닫았어도 다시 결제하지 말라고 알린다", async ({
    page,
  }) => {
    await setup(page, { complete: [notVerified], status: ["PENDING"] });
    await openPaymentWindow(page);
    await page.getByRole("button", { name: "×" }).click();
    await finishPayment(page);
    await expect(page.getByText("차액 결제 확인 중")).toBeVisible({
      timeout: 20_000,
    });
    await expect(page.getByText(/다시 결제하지 마세요/)).toBeVisible();
  });
});

test.describe("차액 결제 뒤 돌아온 화면", () => {
  const back = "/membership/success?type=proration&paymentId=7";
  const done = "결제가 완료되었습니다!";

  test("확정 응답이 끊긴 결제가 환불되는 결제면 환불을 알리고 관리 화면으로 보낸다", async ({
    page,
  }) => {
    await setup(page, { complete: ["drop", "drop", refunded] });
    await page.goto(`${back}&imp_uid=imp_1&imp_success=true`);
    await expect(page.getByText(/전액 환불됩니다/)).toBeVisible();
    await page.getByRole("button", { name: "멤버십 관리로" }).click();
    await expect(page).toHaveURL(/\/membership\/manage$/);
  });

  test("결제사 번호가 없으면 서버가 확인한 결과만 보여 준다", async ({
    page,
  }) => {
    await setup(page, { complete: [notVerified], status: ["FAILED"] });
    await page.goto(back);
    await expect(page.getByText("결제가 완료되지 않았습니다.")).toBeVisible();
    await expect(page.getByText(done)).toHaveCount(0);
  });

  test("실패로 돌아왔거나 결제 번호가 없으면 완료라고 하지 않는다", async ({
    page,
  }) => {
    const calls = await setup(page);
    await page.goto(`${back}&imp_success=false&error_msg=canceled`);
    await expect(page.getByText("canceled")).toBeVisible();
    await page.goto("/membership/success");
    await expect(page.getByText("확인할 결제 정보가 없습니다")).toBeVisible();
    await expect(page.getByText(done)).toHaveCount(0);
    expect(calls.complete).toBe(0);
  });
});
