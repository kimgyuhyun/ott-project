"use client";
import PaymentMethodItem from "@/components/membership/PaymentMethodItem";
import { useState, useEffect } from "react";
import { useProrationPayment } from "@/hooks/useProrationPayment";
import { calculateProrationAmount } from "@/lib/api/proration";
import { getErrorStatus } from "@/lib/errorMessage";
import { PaymentService } from "@/types/payment";
import styles from "./ProrationPaymentModal.module.css";

interface PlanInfo {
  name: string;
  features: string[];
  code: string;
}

interface ProrationPaymentModalProps {
  isOpen: boolean;
  onClose: () => void;
  planInfo: PlanInfo;
  paymentMethod: string;
  onChangePaymentMethod: (method: string) => void;
  selectedPaymentService: PaymentService | "";
  onSelectPaymentService: (service: PaymentService) => void;
  onPay: () => void;
}

type Quote =
  | { status: "loading" }
  | { status: "ready"; amount: number }
  | { status: "unavailable"; reason: string };

export default function ProrationPaymentModal({
  isOpen,
  onClose,
  planInfo,
  paymentMethod,
  onChangePaymentMethod,
  selectedPaymentService,
  onSelectPaymentService,
  onPay,
}: ProrationPaymentModalProps) {
  const [agreed, setAgreed] = useState(false);
  const [showError, setShowError] = useState(false);
  const [errorMessage, setErrorMessage] = useState("");
  // 확인 중인 결제와 반영하지 않고 환불하는 결제는 실패가 아니므로 "차액 결제 실패" 제목을 달지 않는다.
  const [errorTitle, setErrorTitle] = useState("차액 결제 실패");
  const [quote, setQuote] = useState<Quote>({ status: "loading" });

  const { processProrationPayment, isLoading, error } = useProrationPayment();

  // 에러 발생 시 에러 모달 표시
  useEffect(() => {
    if (error) {
      setErrorMessage(error);
      setShowError(true);
    }
  }, [error]);

  // 열 때마다 서버가 청구할 금액을 받아 보여 주고, 그 금액에 새로 동의를 받는다.
  useEffect(() => {
    if (!isOpen) return;
    let ignore = false;
    setAgreed(false);
    setQuote({ status: "loading" });
    calculateProrationAmount(planInfo.code)
      .then(({ amount }) => {
        if (!ignore) setQuote({ status: "ready", amount });
      })
      .catch((err) => {
        if (ignore) return;
        const serverReason =
          getErrorStatus(err) === 400
            ? (err as { response?: { data?: { message?: string } } }).response
                ?.data?.message
            : undefined;
        setQuote({
          status: "unavailable",
          reason:
            serverReason ||
            "결제 금액을 불러오지 못했습니다. 잠시 후 다시 시도해주세요.",
        });
      });
    return () => {
      ignore = true;
    };
  }, [isOpen, planInfo.code]);

  const handlePayment = async () => {
    if (!agreed || quote.status !== "ready") return;
    // '다른 결제 수단' 선택 시에는 PG 선택 필수, 간편 결제는 선택 없어도 진행
    if (paymentMethod === "other" && !selectedPaymentService) return;

    console.log("ProrationPaymentModal - planInfo:", planInfo);
    console.log("ProrationPaymentModal - planCode:", planInfo.code);

    try {
      const result = await processProrationPayment({
        planCode: planInfo.code,
        // 간편 결제인 경우 선택값이 없으면 기본 PG로 'kakao' 사용
        paymentService:
          paymentMethod === "other"
            ? (selectedPaymentService as PaymentService)
            : (selectedPaymentService as PaymentService) || "kakao",
        successUrl: `${window.location.origin}/membership/success`,
        cancelUrl: `${window.location.origin}/membership/cancel`,
      });

      if (result.success) {
        onPay();
      } else {
        if (result.pending) setErrorTitle("차액 결제 확인 중");
        if (result.notApplied) setErrorTitle("플랜에 반영되지 않은 결제");
        setErrorMessage(result.errorMessage || "차액 결제에 실패했습니다.");
        setShowError(true);
      }
    } catch (err) {
      setErrorMessage("차액 결제 처리 중 오류가 발생했습니다.");
      setShowError(true);
    }
  };

  const handleCloseError = () => {
    setShowError(false);
    setErrorMessage("");
    setErrorTitle("차액 결제 실패");
  };

  const amountText =
    quote.status === "ready"
      ? `${quote.amount.toLocaleString()}원`
      : "금액 확인 중...";

  const errorDialog = showError && (
    <div className={styles.errorModal}>
      <div className={styles.errorContent}>
        <h3>{errorTitle}</h3>
        <p>{errorMessage}</p>
        <button onClick={handleCloseError}>확인</button>
      </div>
    </div>
  );

  // 결제 중에 모달을 닫아도 결과 안내는 보여 준다.
  if (!isOpen) return errorDialog;

  return (
    <>
      <div className={styles.prorationPaymentModalOverlay}>
        <div className={styles.prorationPaymentModalContainer}>
          {/* 모달 헤더 */}
          <div className={styles.modalHeader}>
            <h3 className={styles.modalTitle}>플랜 업그레이드 차액 결제</h3>
            <button onClick={onClose} className={styles.closeButton}>
              ×
            </button>
          </div>

          {/* 멤버십 정보 */}
          <div className={styles.membershipInfo}>
            <h4 className={styles.membershipInfoTitle}>{planInfo.name}</h4>
            <ul className={styles.membershipInfoList}>
              {planInfo.features.map((feature, index) => (
                <li key={index} className={styles.membershipInfoItem}>
                  {feature}
                </li>
              ))}
            </ul>
          </div>

          {quote.status === "unavailable" ? (
            <p className={styles.unavailableReason}>{quote.reason}</p>
          ) : (
            <>
              {/* 결제 금액 정보 */}
              <div className={styles.paymentAmountInfo}>
                <div className={styles.paymentAmountRow}>
                  <span className={styles.paymentAmountLabel}>차액 결제</span>
                  <span className={styles.paymentAmountValue}>
                    차액 {amountText}
                  </span>
                </div>
                <div className={styles.paymentTotalRow}>
                  <span className={styles.paymentTotalValue}>{amountText}</span>
                </div>
              </div>

              {/* 결제 수단 선택 */}
              <div className={styles.paymentMethodSection}>
                <h4 className={styles.paymentMethodTitle}>결제 수단</h4>

                {/* 간편 결제 */}
                <div className={styles.paymentMethodOption}>
                  <label className={styles.paymentMethodLabel}>
                    <input
                      type="radio"
                      name="paymentMethod"
                      value="simple"
                      checked={paymentMethod === "simple"}
                      onChange={() => onChangePaymentMethod("simple")}
                      className={styles.paymentMethodRadio}
                    />
                    <span className={styles.paymentMethodText}>간편 결제</span>
                  </label>
                </div>

                {/* 다른 결제 수단 */}
                <div className={styles.paymentMethodOption}>
                  <label className={styles.paymentMethodLabel}>
                    <input
                      type="radio"
                      name="paymentMethod"
                      value="other"
                      checked={paymentMethod === "other"}
                      onChange={() => onChangePaymentMethod("other")}
                      className={styles.paymentMethodRadio}
                    />
                    <span className={styles.paymentMethodText}>
                      다른 결제 수단
                    </span>
                  </label>

                  {paymentMethod === "other" && (
                    <div className={styles.otherPaymentGrid}>
                      <div
                        className={`${styles.paymentMethodCard} ${selectedPaymentService === "kakao" ? styles.paymentMethodCardSelected : ""}`}
                        onClick={() => onSelectPaymentService("kakao")}
                      >
                        <div className={styles.paymentMethodIcon}>
                          <img
                            src="/images/logos/kakao.svg"
                            alt="카카오페이"
                            className={styles.paymentMethodLogo}
                          />
                        </div>
                        <div className={styles.paymentMethodLabel}>
                          카카오페이
                        </div>
                      </div>

                      <div
                        className={`${styles.paymentMethodCard} ${selectedPaymentService === "toss" ? styles.paymentMethodCardSelected : ""}`}
                        onClick={() => onSelectPaymentService("toss")}
                      >
                        <div className={styles.paymentMethodIcon}>
                          <img
                            src="/images/logos/tosspaylogo.jpg"
                            alt="토스페이"
                            className={styles.paymentMethodLogo}
                          />
                        </div>
                        <div className={styles.paymentMethodLabel}>
                          토스페이
                        </div>
                      </div>

                      <div
                        className={`${styles.paymentMethodCard} ${selectedPaymentService === "nice" ? styles.paymentMethodCardSelected : ""}`}
                        onClick={() => onSelectPaymentService("nice")}
                      >
                        <div className={styles.paymentMethodIcon}>
                          <img
                            src="/images/logos/nicepay.png"
                            alt="나이스페이먼츠"
                            className={styles.paymentMethodLogo}
                          />
                        </div>
                        <div className={styles.paymentMethodLabel}>
                          나이스페이먼츠
                        </div>
                      </div>
                    </div>
                  )}
                </div>
              </div>

              {/* 약관 동의 */}
              <div className={styles.agreementSection}>
                <label className={styles.agreementLabel}>
                  <input
                    type="checkbox"
                    checked={agreed}
                    onChange={(e) => setAgreed(e.target.checked)}
                    className={styles.agreementCheckbox}
                  />
                  <span className={styles.agreementText}>
                    플랜 업그레이드 차액 결제에 동의합니다.
                  </span>
                </label>
              </div>

              {/* 결제 버튼 */}
              <button
                onClick={handlePayment}
                disabled={
                  !agreed ||
                  quote.status !== "ready" ||
                  (paymentMethod === "other" && !selectedPaymentService) ||
                  isLoading
                }
                className={`${styles.paymentButton} ${agreed && quote.status === "ready" && (paymentMethod !== "other" || selectedPaymentService) && !isLoading ? styles.paymentButtonEnabled : styles.paymentButtonDisabled}`}
              >
                <span>
                  {isLoading
                    ? "차액 결제 처리 중..."
                    : quote.status === "ready"
                      ? `차액 ${amountText} 결제하기`
                      : amountText}
                </span>
              </button>
            </>
          )}

          {/* 멤버십 안내 섹션 */}
          <div className={styles.membershipNoticeSection}>
            <div className={styles.noticeBox}>
              <h4 className={styles.noticeBoxTitle}>플랜 업그레이드 안내</h4>
              <div className={styles.noticeBoxContent}>
                <p>• 업그레이드 시 남은 기간에 대한 차액이 즉시 결제됩니다.</p>
                <p>
                  • 결제 완료 후 즉시 새로운 플랜 혜택을 이용하실 수 있습니다.
                </p>
                <p>
                  • 다음 정기 결제일부터는 새로운 플랜 가격으로 자동 결제됩니다.
                </p>
                <p>• 낮은 플랜으로 바꾸면 다음 결제일부터 적용됩니다.</p>
                <p>• 결제 금액은 부가가치세(VAT)가 포함된 가격입니다.</p>
              </div>
            </div>

            <div className={styles.noticeBox}>
              <h4 className={styles.noticeBoxTitle}>환불 정책</h4>
              <div className={styles.noticeBoxContent}>
                <p>
                  • 차액은 결제일로부터 7일 이내에 환불할 수 있으며, 결제 후 4화
                  이상을 재생하면 불가합니다.
                </p>
                <p>• 플랜 변경은 다음 결제일부터 다운그레이드만 가능합니다.</p>
                <p>• 기타 문의사항은 고객센터를 통해 문의해 주시기 바랍니다.</p>
              </div>
            </div>
          </div>
        </div>
      </div>

      {errorDialog}
    </>
  );
}
