"use client";
import { useEffect, useState } from "react";
import { useAuth } from "@/lib/AuthContext";
import {
  getMembershipPlans,
  getUserMembership,
  getPaymentMethods,
  getPaymentHistory,
  type MembershipPlan,
  type UserMembership,
  type PaymentMethodResponse,
  type PaymentHistoryItem,
} from "@/lib/api/membership";

export function useMembershipData() {
  const { isAuthenticated, user, isInitialized } = useAuth();
  const [membershipPlans, setMembershipPlans] = useState<MembershipPlan[]>([]);
  const [userMembership, setUserMembership] = useState<UserMembership | null>(
    null,
  );
  const [paymentMethods, setPaymentMethods] = useState<PaymentMethodResponse[]>(
    [],
  );
  const [paymentHistory, setPaymentHistory] = useState<PaymentHistoryItem[]>(
    [],
  );
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    const load = async () => {
      setIsLoading(true);
      setError(null);
      try {
        const plans = await getMembershipPlans();
        setMembershipPlans(plans);

        if (isInitialized && isAuthenticated === true && user) {
          // 하나가 실패해도 나머지는 쓴다. 멤버십을 못 읽은 것은 "멤버십 없음"과 다르므로 오류로 알린다.
          const [membership, methods, history] = await Promise.allSettled([
            getUserMembership(),
            getPaymentMethods(),
            getPaymentHistory(),
          ]);
          if (membership.status === "fulfilled") {
            setUserMembership(membership.value);
          } else {
            setError("멤버십 정보를 불러올 수 없습니다.");
          }
          if (methods.status === "fulfilled") setPaymentMethods(methods.value);
          if (history.status === "fulfilled") setPaymentHistory(history.value);
        }
      } catch (e) {
        setError("멤버십 플랜을 불러올 수 없습니다.");
      } finally {
        setIsLoading(false);
      }
    };
    if (!isInitialized) return; // 초기화 대기
    load();
  }, [isAuthenticated, user, isInitialized]);

  return {
    membershipPlans,
    userMembership,
    paymentMethods,
    paymentHistory,
    isLoading,
    error,
    reloadPaymentMethods: async () => {
      if (isAuthenticated !== true || !user) return;
      try {
        const methods = await getPaymentMethods();
        setPaymentMethods(methods);
      } catch {
        // ignore
      }
    },
    reloadUserMembership: async () => {
      if (isAuthenticated !== true || !user) return;
      try {
        const membership = await getUserMembership();
        setUserMembership(membership);
      } catch {
        // ignore
      }
    },
    reloadPaymentHistory: async () => {
      if (isAuthenticated !== true || !user) return;
      try {
        const history = await getPaymentHistory();
        setPaymentHistory(history);
      } catch {
        // ignore
      }
    },
  };
}
