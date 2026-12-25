"use client";
import { useEffect, useMemo, useState } from "react";
import Link from "next/link";
import Image from "next/image";
import { useMembershipData } from "@/hooks/useMembershipData";
import {
  cancelMembership,
  cancelScheduledPlanChange,
  resumeMembership,
  requestRefund,
  PaymentHistoryItem,
  type UserMembership,
} from "@/lib/api/membership";
import CancelPlanChangeModal from "@/components/membership/CancelPlanChangeModal";
import PaymentMethodChangeModal from "@/components/membership/PaymentMethodChangeModal";
import CancelMembershipModal from "@/components/membership/CancelMembershipModal";
import { useAuth } from "@/lib/AuthContext";
import styles from "./manage.module.css";

function hasStoppedMembership(membership: UserMembership) {
  return (
    !membership.autoRenew &&
    (membership.status === "CANCELED" || membership.status === "EXPIRED")
  );
}

export default function MembershipManagePage() {
  const {
    membershipPlans,
    userMembership,
    paymentMethods,
    paymentHistory,
    isLoading,
    error,
    reloadUserMembership,
    reloadPaymentHistory,
  } = useMembershipData();
  const { user } = useAuth();
  const [isCancelling, setIsCancelling] = useState(false);
  const [isPaymentMethodModalOpen, setIsPaymentMethodModalOpen] =
    useState(false);
  const [showCancelChangeModal, setShowCancelChangeModal] = useState(false);
  const [isCancellingChange, setIsCancellingChange] = useState(false);
  const [showCancelMembershipModal, setShowCancelMembershipModal] =
    useState(false);
  // 해지 요청의 멱등 키. 모달을 여는 시점(= 해지 의도 1회)에 한 번만 만들고 재시도에도 같은 값을 보낸다.
  // 요청할 때마다 새로 만들면 재시도가 서로 다른 키가 돼 서버 멱등 판정이 아무것도 막지 못한다.
  const [cancelIdempotencyKey, setCancelIdempotencyKey] = useState<
    string | null
  >(null);
  const [pastDueCancellation, setPastDueCancellation] = useState<{
    userId: string;
    previousMembership: UserMembership;
  } | null>(null);
  const [isResuming, setIsResuming] = useState(false);
  const [notice, setNotice] = useState<{
    type: "success" | "error";
    title: string;
    message: string;
  } | null>(null);

  // 환불 관련 상태
  const [isLoadingHistory, setIsLoadingHistory] = useState(false);
  const [isRefunding, setIsRefunding] = useState<number | null>(null);

  // 플랜 이름 한국어 매핑
  const translatePlanName = (name?: string | null) => {
    if (!name) return "";
    const map: Record<string, string> = {
      "Basic Monthly": "베이직",
      "Premium Monthly": "프리미엄",
    };
    return map[name] || name;
  };

  // 결제수단 타입 한국어 매핑
  const translatePaymentMethodType = (type: string) => {
    const map: Record<string, string> = {
      CARD: "카드",
      KAKAO_PAY: "카카오페이",
      TOSS_PAY: "토스페이",
      NICE_PAY: "나이스페이",
      BANK_TRANSFER: "계좌이체",
    };
    return map[type] || type;
  };

  // 결제수단 아이콘 매핑
  const getPaymentMethodIcon = (type: string) => {
    const map: Record<string, string> = {
      CARD: "/images/logos/card.png",
      KAKAO_PAY: "/images/logos/kakao.svg",
      TOSS_PAY: "/images/logos/tosspaylogo.jpg",
      NICE_PAY: "/images/logos/nicepay.png",
      BANK_TRANSFER: "/images/logos/bank.png",
    };
    return map[type] || "/images/logos/default.png";
  };

  // 사용자의 현재 플랜 정보
  const planForUser = useMemo(() => {
    if (!userMembership) return null;
    const matched = membershipPlans.find((p) => {
      const byCode =
        p.code && userMembership.planCode && p.code === userMembership.planCode;
      const byName =
        p.name && userMembership.planName && p.name === userMembership.planName;
      return byCode || byName;
    });
    return matched;
  }, [userMembership, membershipPlans]);

  // 결제 예정일 계산 (다음 결제일)
  const nextBillingDate = useMemo(() => {
    if (!userMembership?.nextBillingAt) return null;
    const d = new Date(userMembership.nextBillingAt);
    const y = d.getFullYear();
    const m = String(d.getMonth() + 1).padStart(2, "0");
    const day = String(d.getDate()).padStart(2, "0");
    return `${y}.${m}.${day}`;
  }, [userMembership]);

  // 결제 수단 변경 핸들러 (모달 열기)
  const handleChangePaymentMethod = () => {
    setIsPaymentMethodModalOpen(true);
  };

  // 전환 예약 취소 처리
  const handleCancelScheduledChange = async () => {
    if (isCancellingChange) return;
    setIsCancellingChange(true);
    try {
      await cancelScheduledPlanChange();
      setShowCancelChangeModal(false);
      await reloadUserMembership();
      setNotice({
        type: "success",
        title: "전환 예약 취소",
        message: "플랜 전환 예약이 취소되었습니다.",
      });
    } catch (e) {
      setNotice({
        type: "error",
        title: "실패",
        message: "전환 예약 취소에 실패했습니다. 다시 시도해주세요.",
      });
    } finally {
      setIsCancellingChange(false);
    }
  };

  // 멤버십 해지 핸들러
  const handleCancelMembership = async () => {
    if (!user || !userMembership || isCancelling) return;

    setIsCancelling(true);
    try {
      const result = await cancelMembership(cancelIdempotencyKey ?? undefined);
      const canceledPastDue =
        userMembership.status === "PAST_DUE" && hasStoppedMembership(result);
      setPastDueCancellation(
        canceledPastDue
          ? { userId: user.id, previousMembership: userMembership }
          : null,
      );
      await reloadUserMembership();
      setShowCancelMembershipModal(false);
      setNotice(
        canceledPastDue
          ? null
          : {
              type: "success",
              title: "해지 완료",
              message: "멤버십 해지에 성공했습니다.",
            },
      );
    } catch (error) {
      console.error("멤버십 해지 실패:", error);
      setNotice({
        type: "error",
        title: "실패",
        message: "멤버십 해지에 실패했습니다. 잠시 후 다시 시도해주세요.",
      });
    } finally {
      setIsCancelling(false);
    }
  };

  // 멤버십 정기결제 재시작 핸들러
  const handleResumeMembership = async () => {
    if (isResuming) return;

    setIsResuming(true);
    try {
      await resumeMembership();
      await reloadUserMembership();
      setNotice({
        type: "success",
        title: "정기결제 재시작",
        message: "멤버십 정기결제가 다시 시작되었습니다.",
      });
    } catch (error) {
      console.error("멤버십 재시작 실패:", error);
      setNotice({
        type: "error",
        title: "실패",
        message: "정기결제 재시작에 실패했습니다. 잠시 후 다시 시도해주세요.",
      });
    } finally {
      setIsResuming(false);
    }
  };

  // 결제 내역 로드
  const loadPaymentHistory = async () => {
    setIsLoadingHistory(true);
    try {
      await reloadPaymentHistory();
    } catch (error) {
      console.error("결제 내역 로드 실패:", error);
    } finally {
      setIsLoadingHistory(false);
    }
  };

  // 환불 가능 여부 확인
  const isRefundable = (payment: PaymentHistoryItem) => {
    if (payment.status !== "SUCCEEDED" || payment.refundedAt) return false;

    const paidAt = new Date(payment.paidAt || "");
    const now = new Date();
    const daysDiff = (now.getTime() - paidAt.getTime()) / (1000 * 60 * 60 * 24);

    return daysDiff <= 7; // 7일 이내
  };

  // 환불 요청 핸들러
  const handleRefund = async (paymentId: number) => {
    if (isRefunding) return;

    setIsRefunding(paymentId);
    try {
      await requestRefund(paymentId);
      await loadPaymentHistory(); // 내역 새로고침
      setNotice({
        type: "success",
        title: "환불 완료",
        message: "환불이 성공적으로 처리되었습니다.",
      });
    } catch (error: unknown) {
      console.error("환불 실패:", error);
      const errorMessage = (error as Error).message?.includes(
        "환불 가능 기간을 초과",
      )
        ? "환불 가능 기간(7일)을 초과했습니다."
        : (error as Error).message?.includes("4화 이상을 재생한 경우")
          ? "결제 후 4화 이상을 재생한 경우 환불이 불가합니다."
          : "환불 처리 중 오류가 발생했습니다.";
      setNotice({ type: "error", title: "환불 실패", message: errorMessage });
    } finally {
      setIsRefunding(null);
    }
  };

  // 환불 상태 확인
  const isRefunded = useMemo(() => {
    if (!paymentHistory || paymentHistory.length === 0) return false;
    // 최근 결제가 환불된 상태인지 확인
    const latestPayment = paymentHistory[0];
    return latestPayment.status === "REFUNDED";
  }, [paymentHistory]);

  // 환불 + 해지 상태 확인
  const isRefundedAndCancelled = useMemo(() => {
    return isRefunded && userMembership?.status === "CANCELED";
  }, [isRefunded, userMembership?.status]);

  // 컴포넌트 마운트 시 결제 내역 로드
  useEffect(() => {
    if (userMembership) {
      loadPaymentHistory();
    }
  }, [userMembership]);

  // 해지 응답 뒤 조회가 갱신되기 전에는 해지 직전에 본 객체가 남아 있을 수 있다.
  const showPastDueCancellation =
    pastDueCancellation !== null &&
    pastDueCancellation.userId === user?.id &&
    userMembership !== null &&
    (userMembership === pastDueCancellation.previousMembership ||
      hasStoppedMembership(userMembership));

  useEffect(() => {
    if (pastDueCancellation && !showPastDueCancellation) {
      setPastDueCancellation(null);
    }
  }, [pastDueCancellation, showPastDueCancellation]);

  // 로딩 상태
  if (isLoading) {
    return (
      <div className={styles.manageContainer}>
        <div className={styles.mainContent}>
          <div className={styles.loadingContainer}>
            <div className={styles.loadingSpinner}></div>
            <p className={styles.loadingText}>멤버십 정보를 불러오는 중...</p>
          </div>
        </div>
      </div>
    );
  }

  // 에러 상태
  if (error) {
    return (
      <div className={styles.manageContainer}>
        <div className={styles.mainContent}>
          <div className={styles.errorContainer}>
            <p className={styles.errorText}>{error}</p>
            <button
              className={styles.retryButton}
              onClick={() => window.location.reload()}
            >
              다시 시도
            </button>
          </div>
        </div>
      </div>
    );
  }

  // 멤버십이 없는 경우
  if (!userMembership) {
    return (
      <div className={styles.manageContainer}>
        <div className={styles.mainContent}>
          <div className={styles.noMembershipContainer}>
            <h2 className={styles.noMembershipTitle}>멤버십이 없습니다</h2>
            <p className={styles.noMembershipText}>
              멤버십을 구독하여 다양한 혜택을 누려보세요.
            </p>
            <Link href="/membership" className={styles.subscribeButton}>
              멤버십 구독하기
            </Link>
          </div>
        </div>
      </div>
    );
  }

  // 환불 완료 상태 (환불 + 해지)
  if (isRefundedAndCancelled && !showPastDueCancellation) {
    return (
      <div className={styles.manageContainer}>
        <div className={styles.mainContent}>
          {notice && (
            <div
              className={styles.centerNoticeOverlay}
              onClick={() => setNotice(null)}
            >
              <div
                className={`${styles.centerNoticeBox} ${notice.type === "success" ? styles.centerNoticeSuccess : styles.centerNoticeError}`}
                onClick={(e) => e.stopPropagation()}
              >
                <div className={styles.centerNoticeHeader}>
                  <h4 className={styles.centerNoticeTitle}>{notice.title}</h4>
                  <button
                    className={styles.centerNoticeClose}
                    onClick={() => setNotice(null)}
                  >
                    ✕
                  </button>
                </div>
                <div className={styles.centerNoticeMessage}>
                  {notice.message}
                </div>
              </div>
            </div>
          )}
          {/* 페이지 헤더 */}
          <div className={styles.pageHeader}>
            <h1 className={styles.pageTitle}>내 멤버십 관리</h1>
          </div>

          {/* 환불 완료 화면 */}
          <div className={styles.refundedWrapper}>
            <div className={styles.refundedContainer}>
              <h2 className={styles.refundedTitle}>환불이 완료되었습니다</h2>
              <p className={styles.refundedDesc}>
                멤버십 결제가 환불되었고, 멤버십이 해지되었습니다.
                <br />
                새로운 멤버십을 구독하시려면 멤버십 페이지에서 플랜을
                선택해주세요.
              </p>

              <div className={styles.refundedActions}>
                <Link href="/membership" className={styles.subscribeButton}>
                  새로운 멤버십 구독하기
                </Link>
                <Link href="/membership/guide" className={styles.guideButton}>
                  멤버십 안내 보기
                </Link>
              </div>
            </div>
          </div>
        </div>
      </div>
    );
  }

  // 멤버십이 해지된 경우 (autoRenew: false AND status가 CANCELED)
  if (
    showPastDueCancellation ||
    (!userMembership.autoRenew && userMembership.status === "CANCELED")
  ) {
    return (
      <div className={styles.manageContainer}>
        <div className={styles.mainContent}>
          {notice && (
            <div
              className={styles.centerNoticeOverlay}
              onClick={() => setNotice(null)}
            >
              <div
                className={`${styles.centerNoticeBox} ${notice.type === "success" ? styles.centerNoticeSuccess : styles.centerNoticeError}`}
                onClick={(e) => e.stopPropagation()}
              >
                <div className={styles.centerNoticeHeader}>
                  <h4 className={styles.centerNoticeTitle}>{notice.title}</h4>
                  <button
                    className={styles.centerNoticeClose}
                    onClick={() => setNotice(null)}
                  >
                    ✕
                  </button>
                </div>
                <div className={styles.centerNoticeMessage}>
                  {notice.message}
                </div>
              </div>
            </div>
          )}
          {/* 페이지 헤더 */}
          <div className={styles.pageHeader}>
            <h1 className={styles.pageTitle}>내 멤버십 관리</h1>
          </div>

          {/* 해지 완료 화면 */}
          <div className={styles.cancelledContainer}>
            <h2 className={styles.cancelledTitle}>
              {showPastDueCancellation
                ? "정기결제가 해지되었습니다."
                : "멤버십 정기결제가 해지되었습니다."}
            </h2>
            {showPastDueCancellation ? (
              <>
                <p className={styles.cancelledDesc}>
                  결제가 완료되지 않아 현재 멤버십 혜택을 이용할 수 없습니다.
                </p>
                <Link href="/membership" className={styles.subscribeButton}>
                  새로 구독하기
                </Link>
              </>
            ) : (
              <>
                <p className={styles.cancelledDesc}>
                  만료 예정일까지 이용이 가능합니다.
                </p>

                <button
                  className={styles.restartButton}
                  onClick={handleResumeMembership}
                  disabled={isResuming}
                >
                  {isResuming ? "처리 중..." : "멤버십 다시 시작하기"}
                </button>

                <div className={styles.expirationInfo}>
                  <p className={styles.expirationText}>
                    멤버십 만료 예정일 :{" "}
                    {(() => {
                      const endDate =
                        userMembership.endAt || userMembership.nextBillingAt;
                      if (endDate) {
                        const d = new Date(endDate);
                        const y = d.getFullYear();
                        const m = String(d.getMonth() + 1).padStart(2, "0");
                        const day = String(d.getDate()).padStart(2, "0");
                        return `${y}.${m}.${day}`;
                      }
                      return "정보 없음";
                    })()}
                  </p>
                </div>
              </>
            )}
          </div>
        </div>
      </div>
    );
  }

  // 해지 예약 상태 (autoRenew: false AND status가 ACTIVE)
  const isCancellationScheduled =
    userMembership &&
    !userMembership.autoRenew &&
    userMembership.status === "ACTIVE";

  return (
    <div className={styles.manageContainer}>
      <div className={styles.mainContent}>
        {notice && (
          <div
            className={styles.centerNoticeOverlay}
            onClick={() => setNotice(null)}
          >
            <div
              className={`${styles.centerNoticeBox} ${notice.type === "success" ? styles.centerNoticeSuccess : styles.centerNoticeError}`}
              onClick={(e) => e.stopPropagation()}
            >
              <div className={styles.centerNoticeHeader}>
                <h4 className={styles.centerNoticeTitle}>{notice.title}</h4>
                <button
                  className={styles.centerNoticeClose}
                  onClick={() => setNotice(null)}
                >
                  ✕
                </button>
              </div>
              <div className={styles.centerNoticeMessage}>{notice.message}</div>
            </div>
          </div>
        )}
        {/* 페이지 헤더 */}
        <div className={styles.pageHeader}>
          <h1 className={styles.pageTitle}>내 멤버십 관리</h1>
        </div>

        {/* 현재 멤버십 정보 */}
        <div className={styles.currentMembershipCard}>
          {userMembership.status === "PAST_DUE" && (
            <div className={styles.cancellationNotice}>
              <div className={styles.cancellationNoticeText}>
                <p>
                  결제가 실패해 멤버십 이용이 중지되었습니다. 등록된
                  결제수단으로 결제를 다시 시도합니다. 해지하면 이후 결제
                  재시도는 진행되지 않습니다.
                </p>
              </div>
            </div>
          )}
          {/* 해지 예약 알림 */}
          {isCancellationScheduled && (
            <div className={styles.cancellationNotice}>
              <div className={styles.cancellationNoticeText}>
                <strong>멤버십 해지 예약됨</strong>
                <p>
                  다음 결제일({nextBillingDate})에 멤버십이 해지됩니다.
                  <br />
                  정기결제를 다시 시작하려면 아래 버튼을 클릭하세요.
                </p>
                <button
                  className={styles.resumeButton}
                  onClick={handleResumeMembership}
                  disabled={isResuming}
                >
                  {isResuming ? "처리 중..." : "정기결제 다시 시작"}
                </button>
              </div>
            </div>
          )}

          {/* 결제 예정 멤버십 */}
          <div className={styles.membershipSection}>
            <h3 className={styles.sectionTitle}>결제 예정 멤버십</h3>
            <div className={styles.planInfo}>
              <h4 className={styles.planName}>
                {userMembership.nextPlanName
                  ? translatePlanName(userMembership.nextPlanName)
                  : translatePlanName(planForUser?.name) ||
                    userMembership.planName}
              </h4>
              {userMembership.nextPlanCode && (
                <button
                  className={styles.changePaymentMethodButton}
                  onClick={() => setShowCancelChangeModal(true)}
                >
                  멤버십 변경
                </button>
              )}
            </div>
          </div>

          {/* 결제 수단 */}
          <div className={styles.membershipSection}>
            <h3 className={styles.sectionTitle}>결제 수단</h3>
            <div className={styles.paymentMethodInfo}>
              {/* 현재 결제 수단 정보 */}
              {paymentMethods.length > 0 ? (
                <div className={styles.currentPaymentMethod}>
                  <div className={styles.paymentMethodIcon}>
                    <Image
                      src={getPaymentMethodIcon(paymentMethods[0].type)}
                      alt={translatePaymentMethodType(paymentMethods[0].type)}
                      width={24}
                      height={24}
                      className={styles.paymentMethodIconImage}
                    />
                  </div>
                  <span className={styles.paymentMethodText}>
                    {paymentMethods[0].type === "CARD"
                      ? `${paymentMethods[0].brand || "카드"} ${paymentMethods[0].last4 ? `****${paymentMethods[0].last4}` : ""}`
                      : translatePaymentMethodType(paymentMethods[0].type)}
                  </span>
                </div>
              ) : (
                <div className={styles.noPaymentMethod}>
                  <span className={styles.noPaymentMethodText}>
                    등록된 결제 수단이 없습니다
                  </span>
                </div>
              )}

              {/* 결제 수단 변경 버튼 */}
              <button
                className={styles.changePaymentMethodButton}
                onClick={handleChangePaymentMethod}
              >
                결제 수단 변경
              </button>
            </div>
          </div>

          {/* 결제 예정일 */}
          <div className={styles.membershipSection}>
            <h3 className={styles.sectionTitle}>결제 예정일</h3>
            <div className={styles.detailValue}>
              {nextBillingDate ? (
                userMembership.nextPlanName ? (
                  <>
                    {nextBillingDate}{" "}
                    {translatePlanName(userMembership.nextPlanName)} 결제 예정
                  </>
                ) : (
                  nextBillingDate
                )
              ) : (
                "정보 없음"
              )}
            </div>
          </div>
        </div>

        {/* 환불 가능한 결제 내역 섹션 */}
        <div className={styles.refundSection}>
          <h3 className={styles.sectionTitle}>환불 가능한 결제 내역</h3>
          <div className={styles.refundNotice}>
            <p className={styles.refundNoticeText}>
              • 환불은 결제일로부터 7일 이내에만 가능합니다.
            </p>
            <p className={styles.refundNoticeText}>
              • 결제 후 4화 이상을 재생하면 환불이 불가합니다. 재생을 시작하기만
              해도 재생한 것으로 봅니다.
            </p>
          </div>

          {isLoadingHistory ? (
            <div className={styles.loadingContainer}>
              <div className={styles.loadingSpinner}></div>
              <p className={styles.loadingText}>결제 내역을 불러오는 중...</p>
            </div>
          ) : (
            <div className={styles.paymentHistoryList}>
              {paymentHistory
                .filter(
                  (payment) =>
                    payment.status === "SUCCEEDED" ||
                    payment.status === "REFUNDED",
                )
                .map((payment) => (
                  <div key={payment.paymentId} className={styles.paymentItem}>
                    <div className={styles.paymentInfo}>
                      <div className={styles.paymentDescription}>
                        {payment.planName
                          ? translatePlanName(payment.planName)
                          : "멤버십 결제"}
                      </div>
                      <div className={styles.paymentAmount}>
                        {payment.amount.toLocaleString()}원
                      </div>
                      <div className={styles.paymentDate}>
                        {new Date(payment.paidAt || "").toLocaleDateString(
                          "ko-KR",
                        )}
                      </div>
                    </div>

                    <div className={styles.paymentActions}>
                      {payment.refundedAt ? (
                        <span className={styles.refundedBadge}>환불 완료</span>
                      ) : isRefundable(payment) ? (
                        <button
                          className={styles.refundButton}
                          onClick={() => handleRefund(payment.paymentId)}
                          disabled={isRefunding === payment.paymentId}
                        >
                          {isRefunding === payment.paymentId
                            ? "환불 처리 중..."
                            : "환불하기"}
                        </button>
                      ) : (
                        <span className={styles.nonRefundableBadge}>
                          {new Date(payment.paidAt || "").getTime() +
                            7 * 24 * 60 * 60 * 1000 <
                          new Date().getTime()
                            ? "환불 기간 만료"
                            : "환불 불가"}
                        </span>
                      )}
                    </div>
                  </div>
                ))}

              {paymentHistory.filter(
                (payment) => payment.status === "SUCCEEDED",
              ).length === 0 && (
                <div className={styles.noPaymentHistory}>
                  <p>환불 가능한 결제 내역이 없습니다.</p>
                </div>
              )}
            </div>
          )}
        </div>

        {/* 멤버십 해지 버튼 */}
        <div className={styles.cancelSection}>
          <button
            className={styles.cancelMembershipButton}
            onClick={() => {
              setCancelIdempotencyKey(crypto.randomUUID()); // 이 해지 의도에 대한 키를 여기서 한 번만 만든다
              setShowCancelMembershipModal(true);
            }}
            disabled={isCancelling}
          >
            {isCancelling ? "처리 중..." : "멤버십 해지"}
          </button>
        </div>

        {/* 돌아가기 링크 */}
        <div className={styles.backLinkContainer}>
          <Link href="/membership" className={styles.backLink}>
            ← 멤버십 페이지로 돌아가기
          </Link>
        </div>
      </div>

      {/* 결제 수단 변경 모달 */}
      <PaymentMethodChangeModal
        isOpen={isPaymentMethodModalOpen}
        onClose={() => setIsPaymentMethodModalOpen(false)}
        paymentMethods={paymentMethods}
        onRefresh={reloadUserMembership}
      />

      <CancelPlanChangeModal
        isOpen={showCancelChangeModal}
        nextPlanName={translatePlanName(userMembership.nextPlanName)}
        currentPlanName={translatePlanName(
          planForUser?.name || userMembership.planName,
        )}
        onCancel={() => setShowCancelChangeModal(false)}
        onConfirm={handleCancelScheduledChange}
        isProcessing={isCancellingChange}
      />

      <CancelMembershipModal
        isOpen={showCancelMembershipModal}
        onClose={() => setShowCancelMembershipModal(false)}
        onConfirm={handleCancelMembership}
        planName={translatePlanName(
          userMembership?.planName || planForUser?.name,
        )}
        planCode={userMembership?.planCode}
        concurrentStreams={planForUser?.concurrentStreams}
        maxQuality={planForUser?.maxQuality}
        primaryProfileName={user?.username}
      />
    </div>
  );
}
