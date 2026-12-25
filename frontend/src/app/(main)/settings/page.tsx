"use client";
import { useState, useEffect } from "react";
import Link from "next/link";
import {
  getUserSettings,
  updateUserSettings,
  changePassword,
} from "@/lib/api/user";
import { logoutAllDevices, withdraw } from "@/lib/api/auth";
import { getErrorMessage, getErrorStatus } from "@/lib/errorMessage";
import { useAuth } from "@/lib/AuthContext";
import styles from "./settings.module.css";

/**
 * 설정 페이지
 * 사용자 설정, 비밀번호 변경, 이메일 변경 등
 */
export default function SettingsPage() {
  const { user, logout } = useAuth();
  type Notifications = {
    workUpdates?: boolean;
    communityActivity?: boolean;
    eventBenefits?: boolean;
  };
  type EmailNotifications = { eventBenefits?: boolean };
  type Settings = {
    theme?: string;
    language?: string;
    notifications?: Notifications | boolean;
    emailNotifications?: EmailNotifications;
  };
  const [userSettings, setUserSettings] = useState<Settings | null>(null);
  const [isLoading, setIsLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [isSaving, setIsSaving] = useState(false);

  // 다크모드 적용
  useEffect(() => {
    document.documentElement.setAttribute("data-theme", "dark");
  }, []);

  // 폼 상태
  const [settingsForm, setSettingsForm] = useState({
    notifications: {
      workUpdates: false,
      communityActivity: false,
      eventBenefits: false,
    },
    emailNotifications: {
      eventBenefits: true,
    },
    theme: "light", // light, dark, system
  });

  const [passwordForm, setPasswordForm] = useState({
    currentPassword: "",
    newPassword: "",
    confirmPassword: "",
  });

  // 사용자 설정 로드
  useEffect(() => {
    const loadUserSettings = async () => {
      try {
        setIsLoading(true);
        setError(null);

        const settingsData = await getUserSettings();
        const settings = (settingsData as Settings) || {
          theme: "light",
          language: "ko",
          notifications: {
            workUpdates: false,
            communityActivity: false,
            eventBenefits: false,
          },
          emailNotifications: { eventBenefits: true },
        };

        setUserSettings(settings);
        setSettingsForm({
          notifications: {
            workUpdates:
              (typeof settings.notifications === "object" &&
                settings.notifications?.workUpdates) ||
              false,
            communityActivity:
              (typeof settings.notifications === "object" &&
                settings.notifications?.communityActivity) ||
              false,
            eventBenefits:
              (typeof settings.notifications === "object" &&
                settings.notifications?.eventBenefits) ||
              false,
          },
          emailNotifications: {
            eventBenefits: settings.emailNotifications?.eventBenefits !== false,
          },
          theme: settings.theme || "light",
        });
      } catch (err) {
        console.error("사용자 설정 로드 실패:", err);
        setError("사용자 설정을 불러오는데 실패했습니다.");
      } finally {
        setIsLoading(false);
      }
    };

    loadUserSettings();
  }, []);

  // 설정 저장
  const handleSaveSettings = async () => {
    try {
      setIsSaving(true);
      await updateUserSettings(settingsForm);
      alert("설정이 저장되었습니다.");
    } catch (err) {
      console.error("설정 저장 실패:", err);
      alert("설정 저장에 실패했습니다.");
    } finally {
      setIsSaving(false);
    }
  };

  // 비밀번호 변경
  const handleChangePassword = async () => {
    if (passwordForm.newPassword !== passwordForm.confirmPassword) {
      alert("새 비밀번호가 일치하지 않습니다.");
      return;
    }

    try {
      setIsSaving(true);
      await changePassword({
        currentPassword: passwordForm.currentPassword,
        newPassword: passwordForm.newPassword,
      });

      alert("비밀번호가 변경되었습니다.");
      setPasswordForm({
        currentPassword: "",
        newPassword: "",
        confirmPassword: "",
      });
    } catch (err) {
      console.error("비밀번호 변경 실패:", err);
      alert("비밀번호 변경에 실패했습니다.");
    } finally {
      setIsSaving(false);
    }
  };

  // 로그아웃
  const handleLogout = async () => {
    await logout();
  };

  // 모든 기기에서 로그아웃
  const handleLogoutAll = async () => {
    try {
      setIsSaving(true);
      await logoutAllDevices();
      // 서버가 이 기기의 세션도 끝냈으므로 남은 로그인 흔적을 지우고 로그아웃과 같은 화면으로 보낸다
      localStorage.removeItem("user");
      window.location.href = "/";
    } catch (err) {
      console.error("모든 기기에서 로그아웃 실패:", err);
      if (getErrorStatus(err) === 401) {
        // 이 기기는 이미 로그아웃된 상태다. 다른 기기를 끊으려면 다시 로그인해야 한다
        alert("로그인이 만료되었습니다. 다시 로그인한 뒤 시도해 주세요.");
        window.location.href = "/login";
        return;
      }
      alert("모든 기기에서 로그아웃하지 못했습니다. 다시 시도해 주세요.");
      setIsSaving(false); // 성공 시에는 페이지를 떠나므로 실패 경로에서만 되돌린다
    }
  };

  // 회원탈퇴
  // 되돌릴 수 없는 작업이라 실행 전에 결과를 명시한 확인을 한 번 받는다.
  const handleWithdraw = async () => {
    const confirmed = window.confirm(
      "회원탈퇴 시 계정 정보가 삭제되고 다시 로그인할 수 없습니다.\n이용 중인 멤버십은 즉시 종료되며 남은 기간은 환불되지 않습니다.\n되돌릴 수 없습니다. 정말 탈퇴하시겠습니까?",
    );
    if (!confirmed) return;

    try {
      setIsSaving(true);
      await withdraw();
      // 서버가 세션을 무효화했으므로 클라이언트에 남은 로그인 흔적도 지우고 로그인 화면으로 보낸다
      // (지우지 않으면 다음 화면이 잠깐 로그인 상태로 보인다)
      localStorage.removeItem("user");
      window.location.href = "/login";
    } catch (err) {
      console.error("회원탈퇴 실패:", err);
      // 구독이 남아 있어도 서버가 즉시 해지하고 진행하므로 구독 때문에 실패하지는 않는다.
      // 세션 만료 등 남은 실패 사유는 서버 메시지를 그대로 보여준다
      alert(getErrorMessage(err) ?? "회원탈퇴에 실패했습니다.");
      setIsSaving(false); // 성공 시에는 페이지를 떠나므로 실패 경로에서만 되돌린다
    }
  };

  // 테마 변경
  const handleThemeChange = (theme: string) => {
    setSettingsForm({ ...settingsForm, theme });
    // 테마 변경 로직 구현
    console.log("테마 변경:", theme);
  };

  if (isLoading) {
    return (
      <div className={styles.settingsPageContainer}>
        <div className={styles.settingsLoadingContainer}>
          <div className={styles.settingsLoadingText}>로딩 중...</div>
        </div>
      </div>
    );
  }

  if (error) {
    return (
      <div className={styles.settingsPageContainer}>
        <div className={styles.settingsErrorContainer}>
          <div className={styles.settingsErrorText}>{error}</div>
        </div>
      </div>
    );
  }

  return (
    <div className={styles.settingsPageContainer}>
      <main>
        <div className={styles.settingsContent}>
          {/* 페이지 제목 */}
          <h1 className={styles.settingsPageTitle}>설정</h1>

          {/* 계정 섹션 */}
          <div className={styles.settingsSection}>
            <h2 className={styles.settingsSectionTitle}>계정</h2>

            <div className={styles.accountItem}>
              <div className={styles.accountInfo}>
                <span className={styles.accountLabel}>이메일</span>
                <span className={styles.accountValue}>{user?.email}</span>
              </div>
            </div>

            <div className={styles.accountItem}>
              <div className={styles.accountInfo}>
                <div className={styles.passwordRow}>
                  <span className={styles.accountLabel}>비밀번호</span>
                  <div className={styles.passwordContent}>
                    <div className={styles.passwordValue}>*********</div>
                    <Link
                      href="/settings/password"
                      className={styles.passwordChangeButton}
                    >
                      비밀번호 변경
                    </Link>
                  </div>
                </div>
              </div>
            </div>

            <div className={styles.accountItem}>
              <div className={styles.accountInfo}>
                <span className={styles.accountLabel}>로그아웃</span>
              </div>
              <div className={styles.accountButtons}>
                <button onClick={handleLogout} className={styles.logoutButton}>
                  로그아웃
                </button>
                <button
                  onClick={handleLogoutAll}
                  disabled={isSaving}
                  className={styles.logoutAllButton}
                >
                  모든 기기에서 로그아웃
                </button>
              </div>
            </div>

            <div className={styles.accountItem}>
              <div className={styles.accountInfo}>
                <span className={styles.accountLabel}>회원탈퇴</span>
                <span className={styles.accountDescription}>
                  계정 정보가 삭제되며 되돌릴 수 없습니다.
                </span>
              </div>
              <div className={styles.accountButtons}>
                <button
                  onClick={handleWithdraw}
                  disabled={isSaving}
                  className={styles.withdrawButton}
                >
                  회원탈퇴
                </button>
              </div>
            </div>
          </div>

          {/* 알림 섹션 */}
          <div className={styles.settingsSection}>
            <h2 className={styles.settingsSectionTitle}>알림</h2>

            <div className={styles.notificationGroup}>
              <h3 className={styles.notificationGroupTitle}>알림 수신</h3>
              <div className={styles.checkboxGroup}>
                <label className={styles.checkboxItem}>
                  <input
                    type="checkbox"
                    checked={settingsForm.notifications.workUpdates}
                    onChange={(e) =>
                      setSettingsForm({
                        ...settingsForm,
                        notifications: {
                          ...settingsForm.notifications,
                          workUpdates: e.target.checked,
                        },
                      })
                    }
                    className={styles.checkbox}
                  />
                  <span className={styles.checkboxLabel}>
                    관심있는 작품의 업데이트 소식
                  </span>
                </label>

                <label className={styles.checkboxItem}>
                  <input
                    type="checkbox"
                    checked={settingsForm.notifications.communityActivity}
                    onChange={(e) =>
                      setSettingsForm({
                        ...settingsForm,
                        notifications: {
                          ...settingsForm.notifications,
                          communityActivity: e.target.checked,
                        },
                      })
                    }
                    className={styles.checkbox}
                  />
                  <span className={styles.checkboxLabel}>
                    커뮤니티 활동 소식
                  </span>
                </label>

                <label className={styles.checkboxItem}>
                  <input
                    type="checkbox"
                    checked={settingsForm.notifications.eventBenefits}
                    onChange={(e) =>
                      setSettingsForm({
                        ...settingsForm,
                        notifications: {
                          ...settingsForm.notifications,
                          eventBenefits: e.target.checked,
                        },
                      })
                    }
                    className={styles.checkbox}
                  />
                  <span className={styles.checkboxLabel}>
                    이벤트 및 혜택 정보 소식
                  </span>
                </label>
              </div>
            </div>

            <div className={styles.notificationGroup}>
              <h3 className={styles.notificationGroupTitle}>이메일 알림</h3>
              <div className={styles.checkboxGroup}>
                <label className={styles.checkboxItem}>
                  <input
                    type="checkbox"
                    checked={settingsForm.emailNotifications.eventBenefits}
                    onChange={(e) =>
                      setSettingsForm({
                        ...settingsForm,
                        emailNotifications: {
                          ...settingsForm.emailNotifications,
                          eventBenefits: e.target.checked,
                        },
                      })
                    }
                    className={styles.checkbox}
                  />
                  <span className={styles.checkboxLabel}>
                    이벤트 및 혜택 정보 소식
                  </span>
                </label>
              </div>
            </div>
          </div>
        </div>
      </main>
    </div>
  );
}
