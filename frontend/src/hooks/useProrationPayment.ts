import { useRef, useState } from "react";
import type { IamportResponse, IamportRequestPayData } from "@/types/iamport";
import {
  createProrationCheckout,
  processProrationPayment as completeProrationPayment,
} from "@/lib/api/proration";
import {
  loadPortOne,
  preferPortOnePopup,
  getPortOneMerchantCode,
} from "@/lib/portone/loadPortOne";
import { useAuth } from "@/lib/AuthContext";
import {
  PaymentError,
  PaymentErrorCode,
  ValidPgCode,
  PaymentService,
  PaymentState,
  isValidPg,
  isRetryableError,
  delay,
  validatePaymentResponse,
} from "@/types/payment";

interface ProrationPaymentRequest {
  planCode: string;
  paymentService: PaymentService;
  successUrl?: string;
  cancelUrl?: string;
}

interface ProrationPaymentResult {
  success: boolean;
  paymentId?: number;
  errorMessage?: string;
  redirectUrl?: string | null;
}

export const useProrationPayment = () => {
  const [paymentState, setPaymentState] = useState<PaymentState>({
    status: "idle",
    retryCount: 0,
  });
  const { user } = useAuth();
  // 진행 중인 결제 의도의 멱등키. 결제창이 끝나거나 서버가 실패로 답하면 비운다.
  const checkoutIntentRef = useRef<{
    key: string;
    planCode: string;
    paymentService: PaymentService;
  } | null>(null);

  // PG 매핑 - 타입 안전성 강화
  const PG_MAP: Record<PaymentService, ValidPgCode> = {
    kakao: "kakaopay.TC0ONETIME",
    toss: "tosspayments",
    nice: "nice",
  };

  // 로깅 함수
  const logPaymentEvent = (event: string, data: Record<string, unknown>) => {
    console.log(`[ProrationPayment] ${event}:`, {
      timestamp: new Date().toISOString(),
      userId: user?.id,
      ...data,
    });
  };

  const processProrationPayment = async (
    request: ProrationPaymentRequest,
  ): Promise<ProrationPaymentResult> => {
    setPaymentState((prev) => ({
      ...prev,
      status: "loading",
      error: undefined,
    }));

    logPaymentEvent("Proration payment initiated", {
      planCode: request.planCode,
      paymentService: request.paymentService,
    });

    // 같은 의도의 재시도(응답 유실 뒤 다시 누름)에는 같은 키를 보내 서버가 첫 응답을 돌려주게 한다.
    // 플랜이나 결제 서비스를 바꿨으면 다른 의도다(같은 키에 다른 내용을 보내면 서버가 422 로 거절한다).
    const intent = checkoutIntentRef.current;
    const idempotencyKey =
      intent &&
      intent.planCode === request.planCode &&
      intent.paymentService === request.paymentService
        ? intent.key
        : crypto.randomUUID();
    checkoutIntentRef.current = {
      key: idempotencyKey,
      planCode: request.planCode,
      paymentService: request.paymentService,
    };

    try {
      // 1. 백엔드에서 차액 결제 세션 생성
      const checkoutResponse = await createProrationCheckout(
        request.planCode,
        idempotencyKey,
        request.successUrl,
        request.cancelUrl,
        request.paymentService,
      );

      logPaymentEvent("Proration checkout created", {
        paymentId: checkoutResponse.paymentId,
        amount: checkoutResponse.amount,
        providerSessionId: checkoutResponse.providerSessionId,
      });

      // 2. 아임포트 SDK 로드 대기
      logPaymentEvent("Waiting for SDK to load", {});
      const IMP = await loadPortOne();

      if (!IMP) {
        logPaymentEvent("SDK load failed", {});
        throw new PaymentError(
          PaymentErrorCode.SDK_NOT_LOADED,
          "아임포트 SDK를 불러올 수 없습니다. 페이지를 새로고침해주세요.",
        );
      }

      logPaymentEvent("SDK loaded successfully", { hasIMP: !!IMP });

      // 3. SDK 초기화
      try {
        const merchantCode = getPortOneMerchantCode();
        IMP.init(merchantCode);
        logPaymentEvent("SDK initialized", { merchantCode });
      } catch (initError) {
        logPaymentEvent("SDK initialization failed", { error: initError });
        throw new PaymentError(
          PaymentErrorCode.SDK_NOT_LOADED,
          "아임포트 SDK 초기화에 실패했습니다.",
          initError as Error,
        );
      }

      // 4. 차액 결제 요청
      return new Promise((resolve) => {
        // PG 코드 검증 및 변환
        const pg = PG_MAP[request.paymentService] || "kakaopay.TC0ONETIME";

        if (!isValidPg(pg)) {
          const error = new PaymentError(
            PaymentErrorCode.INVALID_PG,
            `지원하지 않는 PG 코드입니다: ${pg}`,
          );
          logPaymentEvent("Invalid PG code", {
            pg,
            paymentService: request.paymentService,
          });
          resolve({
            success: false,
            errorMessage: error.message,
          });
          return;
        }

        const paymentData: IamportRequestPayData = {
          pg,
          pay_method: "card",
          merchant_uid: checkoutResponse.providerSessionId,
          amount: checkoutResponse.amount,
          name: "플랜 업그레이드 차액 결제",
          buyer_email: user?.email || "",
          buyer_name: user?.username || "",
          // 모바일 리다이렉트 흐름에서는 이 콜백이 실행되지 않으므로, success 페이지가
          // paymentId/type + 아임포트가 붙여주는 imp_uid로 확정 API를 호출한다.
          m_redirect_url:
            window.location.origin +
            "/membership/success?paymentId=" +
            checkoutResponse.paymentId +
            "&type=proration",
          popup: preferPortOnePopup(),
        };

        logPaymentEvent("Proration payment data prepared", {
          pg,
          amount: paymentData.amount,
          merchant_uid: paymentData.merchant_uid,
        });

        IMP.request_pay(paymentData, async (response: IamportResponse) => {
          // 결제창이 끝났다(성공·실패·취소 모두). 다음 결제는 새 키로 한다.
          checkoutIntentRef.current = null;
          // 응답 타입 검증
          const validation = validatePaymentResponse(response);
          if (!validation.isValid) {
            logPaymentEvent("Invalid proration payment response", {
              response,
              error: validation.error,
            });
            const error = new PaymentError(
              PaymentErrorCode.INVALID_PAYMENT_DATA,
              validation.error || "유효하지 않은 결제 응답입니다.",
            );
            setPaymentState((prev) => ({ ...prev, status: "error", error }));
            resolve({
              success: false,
              errorMessage: error.message,
            });
            return;
          }

          logPaymentEvent("Proration payment response received", {
            success: response.success,
            error_msg: response.error_msg,
            imp_uid: response.imp_uid,
          });

          if (response.success) {
            // 결제 성공 시: imp_uid로 서버가 아임포트 재검증 후 차액 결제 확정 + 플랜 즉시 변경(단일 호출)
            // (과거: checkPaymentStatus로 SUCCEEDED를 먼저 요구했으나, 백엔드 complete는 PENDING을 요구해 서로 모순 → 항상 실패했음)
            try {
              if (!response.imp_uid) {
                throw new Error("결제 식별자(imp_uid)가 없습니다.");
              }
              const result = await completeProrationPayment(
                checkoutResponse.paymentId,
                response.imp_uid,
              );
              if (!result.success) {
                // 다른 탭에서 이미 올린 플랜이거나 구독이 끝났다. 구독은 그대로이고 이번 차액은 서버가 전액 환불한다.
                const error = new PaymentError(
                  PaymentErrorCode.PAYMENT_FAILED,
                  result.errorMessage || "차액 결제에 실패했습니다.",
                );
                setPaymentState((prev) => ({
                  ...prev,
                  status: "error",
                  error,
                }));
                resolve({ success: false, errorMessage: error.message });
                return;
              }
              logPaymentEvent("Proration payment completed", {
                paymentId: checkoutResponse.paymentId,
                planChangeResult: result.planChangeResult,
              });

              setPaymentState((prev) => ({
                ...prev,
                status: "success",
                paymentId: checkoutResponse.paymentId,
              }));

              resolve({
                success: true,
                paymentId: checkoutResponse.paymentId,
                redirectUrl: checkoutResponse.redirectUrl,
              });
            } catch (completeError) {
              logPaymentEvent("Proration payment completion failed", {
                error: completeError,
                paymentId: checkoutResponse.paymentId,
              });
              const error = new PaymentError(
                PaymentErrorCode.STATUS_CHECK_FAILED,
                "차액 결제 처리에 실패했습니다.",
                completeError as Error,
              );
              setPaymentState((prev) => ({ ...prev, status: "error", error }));
              resolve({
                success: false,
                errorMessage: error.message,
              });
            }
          } else {
            logPaymentEvent("Proration payment failed", {
              error_msg: response.error_msg,
              imp_uid: response.imp_uid,
            });
            const error = new PaymentError(
              PaymentErrorCode.PAYMENT_FAILED,
              response.error_msg || "차액 결제에 실패했습니다.",
            );
            setPaymentState((prev) => ({ ...prev, status: "error", error }));
            resolve({
              success: false,
              errorMessage: error.message,
            });
          }
        });
      });
    } catch (err) {
      logPaymentEvent("Proration payment process error", { error: err });

      let paymentError: PaymentError;
      const response = (
        err as {
          response?: { status?: number; data?: { message?: string } };
        }
      )?.response;
      // 서버가 답한 실패면 이 의도는 끝났다. 응답 자체를 못 받았으면 같은 키로 다시 보내야 한다.
      if (response) {
        checkoutIntentRef.current = null;
      }
      if (err instanceof PaymentError) {
        paymentError = err;
      } else if (response?.status === 409 || response?.status === 422) {
        paymentError = new PaymentError(
          PaymentErrorCode.CHECKOUT_FAILED,
          response.data?.message || "결제를 시작할 수 없습니다.",
          err as Error,
        );
      } else if (err instanceof Error) {
        paymentError = new PaymentError(
          PaymentErrorCode.NETWORK_ERROR,
          "차액 결제 처리 중 오류가 발생했습니다.",
          err,
        );
      } else {
        paymentError = new PaymentError(
          PaymentErrorCode.NETWORK_ERROR,
          "알 수 없는 오류가 발생했습니다.",
        );
      }

      setPaymentState((prev) => ({
        ...prev,
        status: "error",
        error: paymentError,
      }));
      return {
        success: false,
        errorMessage: paymentError.message,
      };
    } finally {
      setPaymentState((prev) => ({ ...prev, status: "idle" }));
    }
  };

  const checkProrationPayment = async (paymentId: number): Promise<boolean> => {
    try {
      // 백엔드에서 결제 상태 확인
      const { checkPaymentStatus } = await import("@/lib/api/membership");
      const status = await checkPaymentStatus(paymentId);
      logPaymentEvent("Proration payment status checked", {
        paymentId,
        status: status.status,
      });
      return status.status === "SUCCEEDED";
    } catch (err) {
      logPaymentEvent("Proration payment status check failed", {
        paymentId,
        error: err,
      });
      return false;
    }
  };

  // 재시도 로직이 포함된 차액 결제 처리
  const processProrationPaymentWithRetry = async (
    request: ProrationPaymentRequest,
    maxRetries = 3,
  ): Promise<ProrationPaymentResult> => {
    for (let attempt = 1; attempt <= maxRetries; attempt++) {
      try {
        setPaymentState((prev) => ({ ...prev, retryCount: attempt - 1 }));
        const result = await processProrationPayment(request);

        if (result.success) {
          setPaymentState((prev) => ({ ...prev, retryCount: 0 }));
          return result;
        }

        // 실패한 경우 재시도 가능한지 확인
        if (attempt === maxRetries) {
          return result;
        }

        logPaymentEvent("Retrying proration payment", { attempt, maxRetries });
        await delay(1000 * attempt); // 지수 백오프
      } catch (error) {
        if (attempt === maxRetries) {
          throw error;
        }
        logPaymentEvent("Proration payment attempt failed, retrying", {
          attempt,
          error,
        });
        await delay(1000 * attempt);
      }
    }

    throw new PaymentError(
      PaymentErrorCode.PAYMENT_FAILED,
      "최대 재시도 횟수를 초과했습니다.",
    );
  };

  return {
    processProrationPayment,
    processProrationPaymentWithRetry,
    checkProrationPayment,
    isLoading: paymentState.status === "loading",
    error: paymentState.error?.message || null,
    paymentState,
    clearError: () =>
      setPaymentState((prev) => ({ ...prev, error: undefined })),
  };
};
