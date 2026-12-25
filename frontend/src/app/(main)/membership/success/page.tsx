"use client";
import { useEffect, useState, Suspense } from "react";
import { useRouter, useSearchParams } from "next/navigation";
import styles from "./success.module.css";
import { completePayment, checkPaymentStatus } from "@/lib/api/membership";
import { processProrationPayment } from "@/lib/api/proration";
import {
  PAYMENT_PENDING_MESSAGE,
  PRORATION_PENDING_MESSAGE,
  resolveConfirmOutcome,
  resolveProrationOutcome,
} from "@/lib/paymentConfirmation";

// 모바일 결제(m_redirect_url)는 결제창 콜백이 실행되지 않으므로,
// 이 페이지가 리다이렉트 파라미터(paymentId/type/imp_uid)로 확정 API를 직접 호출한다.
// 성공은 서버가 확정했다고 답한 결제에만 보여 준다.
type ConfirmState =
  | { status: "confirming" | "success" }
  | { status: "problem"; title: string; message: string; toManage?: boolean };

function PaymentSuccessContent() {
  const router = useRouter();
  const searchParams = useSearchParams();
  const [confirmState, setConfirmState] = useState<ConfirmState>({
    status: "confirming",
  });

  useEffect(() => {
    // imp_uid 가 없어도 우리 결제 번호로 묻는다. 이미 처리된 결제면 서버가 결과를 준다.
    const impUid = searchParams.get("imp_uid") ?? "";
    const paymentId = Number(searchParams.get("paymentId"));
    const isProration = searchParams.get("type") === "proration";
    const impSuccess =
      searchParams.get("imp_success") ?? searchParams.get("success");

    // 아임포트가 실패로 리다이렉트한 경우
    if (impSuccess === "false") {
      setConfirmState({
        status: "problem",
        title: "결제에 실패했습니다",
        message: searchParams.get("error_msg") || "결제에 실패했습니다.",
        toManage: isProration,
      });
      return;
    }

    if (!paymentId) {
      setConfirmState({
        status: "problem",
        title: "확인할 결제 정보가 없습니다",
        message: "멤버십 관리에서 결제 내역을 확인해주세요.",
        toManage: true,
      });
      return;
    }

    // 모바일 리다이렉트 흐름: 서버 확정 API 호출(서버가 아임포트 재검증 후 지급/플랜 변경)
    (async () => {
      const readStatus = async () =>
        (await checkPaymentStatus(paymentId)).status;
      const outcome = isProration
        ? await resolveProrationOutcome(
            () => processProrationPayment(paymentId, impUid),
            readStatus,
          )
        : await resolveConfirmOutcome(
            () => completePayment(paymentId, impUid),
            readStatus,
          );
      switch (outcome.status) {
        case "SUCCEEDED":
          setConfirmState({ status: "success" });
          break;
        case "NOT_APPLIED":
          setConfirmState({
            status: "problem",
            title: isProration
              ? "플랜에 반영되지 않은 결제입니다"
              : "멤버십에 반영되지 않은 결제입니다",
            message: outcome.message,
            toManage: true,
          });
          break;
        case "PENDING":
          setConfirmState({
            status: "problem",
            title: "결제를 확인하는 중입니다",
            message: isProration
              ? PRORATION_PENDING_MESSAGE
              : PAYMENT_PENDING_MESSAGE,
            toManage: true,
          });
          break;
        case "FAILED":
          setConfirmState({
            status: "problem",
            title: "결제에 실패했습니다",
            message: "결제가 완료되지 않았습니다.",
            toManage: isProration,
          });
      }
    })();
  }, [searchParams]);

  if (confirmState.status === "confirming") {
    return (
      <div className={styles.container}>
        <main className={styles.main}>
          <div className={styles.successCard}>
            <h1 className={styles.title}>결제를 확정하는 중입니다...</h1>
            <p className={styles.message}>잠시만 기다려주세요.</p>
          </div>
        </main>
      </div>
    );
  }

  if (confirmState.status === "problem") {
    return (
      <div className={styles.container}>
        <main className={styles.main}>
          <div className={styles.successCard}>
            <h1 className={styles.title}>{confirmState.title}</h1>
            <p className={styles.message}>{confirmState.message}</p>
            <div className={styles.actions}>
              <button
                onClick={() =>
                  router.push(
                    confirmState.toManage
                      ? "/membership/manage"
                      : "/membership",
                  )
                }
                className={styles.primaryButton}
              >
                {confirmState.toManage ? "멤버십 관리로" : "멤버십 페이지로"}
              </button>
              <button
                onClick={() => router.push("/")}
                className={styles.secondaryButton}
              >
                홈으로
              </button>
            </div>
          </div>
        </main>
      </div>
    );
  }

  return (
    <div className={styles.container}>
      <main className={styles.main}>
        <div className={styles.successCard}>
          <div className={styles.successIcon}>
            <svg width="64" height="64" viewBox="0 0 24 24" fill="none">
              <circle
                cx="12"
                cy="12"
                r="10"
                fill="#4CAF50"
                stroke="#4CAF50"
                strokeWidth="2"
              />
              <path
                d="M9 12l2 2 4-4"
                stroke="white"
                strokeWidth="2"
                strokeLinecap="round"
                strokeLinejoin="round"
              />
            </svg>
          </div>

          <h1 className={styles.title}>결제가 완료되었습니다!</h1>
          <p className={styles.message}>
            멤버십이 정상적으로 활성화되었습니다.
            <br />
            이제 모든 콘텐츠를 자유롭게 이용하실 수 있습니다.
          </p>

          <div className={styles.actions}>
            <button
              onClick={() => router.push("/membership/guide")}
              className={styles.primaryButton}
            >
              멤버십 확인
            </button>
            <button
              onClick={() => router.push("/")}
              className={styles.secondaryButton}
            >
              아니요
            </button>
          </div>
        </div>
      </main>
    </div>
  );
}

export default function PaymentSuccessPage() {
  return (
    <Suspense
      fallback={
        <div className={styles.container}>
          <main className={styles.main}>로딩 중...</main>
        </div>
      }
    >
      <PaymentSuccessContent />
    </Suspense>
  );
}
