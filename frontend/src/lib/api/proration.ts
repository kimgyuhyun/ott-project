// 차액 결제 관련 API 함수들
import { PaymentService } from "@/types/payment";

// API 기본 설정: 항상 동일 오리진 프록시 사용
const API_BASE = "";

// 공통 fetch 함수
async function apiCall<T>(
  endpoint: string,
  options: RequestInit = {},
  expectJson: boolean = true,
): Promise<T> {
  const url = `${API_BASE}${endpoint}`;

  const response = await fetch(url, {
    ...options,
    credentials: "include", // 세션 쿠키 포함
    headers: {
      "Content-Type": "application/json",
      ...options.headers,
    },
  });

  if (!response.ok) {
    const errorText = await response.text();
    // 호출자가 "서버가 거절함"과 "응답을 못 받음"을 구분할 수 있게 상태와 서버 문구를 함께 넘긴다.
    let message: string | undefined;
    try {
      message = JSON.parse(errorText)?.message;
    } catch {
      message = undefined;
    }
    throw Object.assign(
      new Error(`API Error: ${response.status} ${errorText}`),
      { response: { status: response.status, data: { message } } },
    );
  }

  // JSON 미기대 응답은 바로 종료 (void 응답 처리)
  if (!expectJson) {
    return undefined as T;
  }

  // 응답이 비어있으면 undefined 반환 (환불 API 등)
  const contentType = response.headers.get("content-type");
  if (!contentType || !contentType.includes("application/json")) {
    return undefined as T;
  }

  const text = await response.text();
  if (!text.trim()) {
    return undefined as T;
  }

  return JSON.parse(text);
}

// 차액 결제 세션 생성 (idempotencyKey: 필수, UUID. 같은 결제 의도의 재시도에는 같은 키를 보낸다)
export async function createProrationCheckout(
  planCode: string,
  idempotencyKey: string,
  successUrl?: string,
  cancelUrl?: string,
  paymentService?: PaymentService,
) {
  return apiCall<ProrationCheckoutResponse>("/api/payments/proration", {
    method: "POST",
    body: JSON.stringify({
      planCode,
      idempotencyKey,
      successUrl,
      cancelUrl,
      paymentService,
    }),
  });
}

// 차액 결제 완료 처리 (imp_uid로 서버가 아임포트 재검증 후 플랜 즉시 변경)
// 응답을 받지 못했거나 5xx 면 서버가 처리를 끝냈는지 알 수 없어 한 번 더 보낸다.
// 이미 처리된 결제면 서버가 다시 처리하지 않고 실제 결과를 돌려준다.
export async function processProrationPayment(
  paymentId: number,
  impUid: string,
) {
  const send = () =>
    apiCall<ProrationPaymentResponse>(
      `/api/payments/proration/${paymentId}/complete`,
      {
        method: "POST",
        body: JSON.stringify({ impUid }),
      },
    );
  try {
    return await send();
  } catch (error) {
    const status = (error as { response?: { status?: number } }).response
      ?.status;
    if (status !== undefined && status < 500) {
      throw error;
    }
    return send();
  }
}

// 차액 계산 조회
export async function calculateProrationAmount(planCode: string) {
  return apiCall<ProrationAmountResponse>(
    `/api/payments/proration/calculate?planCode=${planCode}`,
  );
}

// 타입 정의
export interface ProrationCheckoutResponse {
  paymentId: number;
  providerSessionId: string;
  amount: number;
  pg?: string;
  redirectUrl?: string;
}

export interface ProrationPaymentResponse {
  success: boolean; // false 면 플랜이 바뀌지 않았고 결제한 차액은 전액 환불된다(errorMessage 에 안내)
  paymentId: number;
  planChangeResult?: {
    changeType: "UPGRADE";
    effectiveDate: string;
    prorationAmount: number;
    message: string;
  };
  errorMessage?: string;
}

export interface ProrationAmountResponse {
  prorationAmount: number;
  currentPlan: {
    name: string;
    monthlyPrice: number;
  };
  targetPlan: {
    name: string;
    monthlyPrice: number;
  };
  remainingDays: number;
}
