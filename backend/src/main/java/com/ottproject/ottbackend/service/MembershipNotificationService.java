package com.ottproject.ottbackend.service;

import com.ottproject.ottbackend.entity.MembershipPlan;
import com.ottproject.ottbackend.entity.MembershipSubscription;
import com.ottproject.ottbackend.entity.User;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * MembershipNotificationService
 *
 * 큰 흐름
 * - 구독 말일 해지 예약 및 재시도 실패로 인한 해지 등 주요 이벤트를 이메일로 안내한다.
 * - 트랜잭션 안에서 불리면 커밋이 끝난 뒤에 보낸다(send 주석).
 * - 운영에서는 HTML 템플릿/다국어/발송 모듈 분리를 권장한다.
 *
 * 메서드 개요
 * - sendCancelAtPeriodEnd: 말일 해지 예약 안내 메일 발송
 * - sendCanceledDueToDunning: 결제 실패 누적으로 인한 해지 안내 메일 발송
 * - sendPlanChangeNotification: 플랜 변경 완료 안내 메일 발송
 * - sendPlanChangeReminder: 플랜 변경 예정 안내 메일 발송 (스케줄러)
 * - send: 발송 시점 결정(트랜잭션 안이면 커밋 뒤, 밖이면 즉시)
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MembershipNotificationService { // 알림 메일 서비스

    private final JavaMailSender mailSender; // 메일 발송기

    @Value("${spring.mail.username:no-reply@example.com}")
    private String fromEmail; // 발신 이메일(설정 값)

    public void sendCancelAtPeriodEnd(User user, MembershipSubscription sub) { // 말일 해지 예약 안내
        if (user == null || user.getEmail() == null) return; // 수신자 확인
        SimpleMailMessage msg = new SimpleMailMessage(); // 텍스트 메일
        msg.setFrom(fromEmail); // 발신자
        msg.setTo(user.getEmail()); // 수신자
        String planLabel = getPlanLabel(sub != null ? sub.getMembershipPlan() : null); // 플랜 라벨 계산
        msg.setSubject("[OTT] 멤버십 말일 해지 예약 안내"); // 제목
        msg.setText("안녕하세요, " + user.getName() + "님.\n\n" + "멤버십이 말일 해지로 예약되었습니다. 만료일까지는 혜택이 유지되며, 이후 자동 갱신되지 않습니다.\n"
                + "플랜: "
                + planLabel + "\n" + (sub.getEndAt() != null ? ("만료일: " + sub.getEndAt()) : "")
                + "\n\n" + "감사합니다."); // 본문
        send(msg); // 발송
    }

    public void sendCanceledDueToDunning(User user, MembershipSubscription sub) { // 연체로 인한 해지 안내
        if (user == null || user.getEmail() == null) return; // 수신자 확인
        SimpleMailMessage msg = new SimpleMailMessage(); // 텍스트 메일
        msg.setFrom(fromEmail); // 발신자
        msg.setTo(user.getEmail()); // 수신자
        String planLabel = getPlanLabel(sub != null ? sub.getMembershipPlan() : null); // 플랜 라벨 계산
        msg.setSubject("[OTT] 결제 실패로 인한 멤버십 해지 안내"); // 제목
        msg.setText("안녕하세요, " + user.getName() + "님.\n\n" + "등록된 결제수단으로 여러 차례 결제 재시도를 진행했으나 모두 실패하여 멤버십이 해지되었습니다.\n"
                + "플랜: "
                + planLabel + "\n" + "다시 구독하시려면 결제수단을 확인한 뒤 구독을 신청해주세요.\n\n"
                + "감사합니다."); // 본문
        send(msg); // 발송
    }

    public void sendPastDueCancellation(User user) {
        if (user == null || user.getEmail() == null) return;
        SimpleMailMessage msg = new SimpleMailMessage();
        msg.setFrom(fromEmail);
        msg.setTo(user.getEmail());
        msg.setSubject("[OTT] 멤버십 정기결제 해지 안내");
        msg.setText("결제가 완료되지 않은 상태에서 정기결제를 해지하셨습니다. 이후 결제 재시도는 진행되지 않습니다. "
                + "결제가 실패한 시점부터 멤버십 혜택은 이용할 수 없으며, 다시 이용하시려면 새로 구독해 주세요.");
        send(msg);
    }

    /**
     * 플랜 변경 완료 안내 메일 발송
     * - 다운그레이드 시 다음 결제일부터 적용 완료 안내
     */
    public void sendPlanChangeNotification(User user, MembershipSubscription subscription, MembershipPlan newPlan) {
        if (user == null || user.getEmail() == null) return; // 수신자 확인

        SimpleMailMessage msg = new SimpleMailMessage(); // 텍스트 메일
        msg.setFrom(fromEmail); // 발신자
        msg.setTo(user.getEmail()); // 수신자
        msg.setSubject("[OTT] 멤버십 플랜 변경 완료 안내"); // 제목
        String planLabel = getPlanLabel(newPlan); // 플랜 라벨 계산
        msg.setText("안녕하세요, " + user.getName() + "님.\n\n" + "요청하신 멤버십 플랜 변경이 완료되었습니다.\n"
                + "새로운 플랜: "
                + planLabel + "\n" + "월 요금: "
                + newPlan.getPrice() + "원\n" + "적용일: "
                + LocalDateTime.now().toLocalDate() + "\n\n" + "새로운 플랜의 혜택을 즐겨보세요!\n\n"
                + "감사합니다."); // 본문
        send(msg); // 발송
    }

    /**
     * 플랜 변경 예정 안내 메일 발송 (스케줄러)
     * - 다운그레이드 예정인 사용자에게 3일 전 안내
     */
    @Scheduled(cron = "0 0 9 * * *") // 매일 오전 9시 실행
    // 현재 본문은 스텁이라 무해하지만, 구현되면 안내 메일이 인스턴스 수만큼 중복 발송된다.
    @SchedulerLock(
            name = "MembershipNotificationService_sendPlanChangeReminder",
            lockAtMostFor = "PT10M",
            lockAtLeastFor = "PT30S")
    public void sendPlanChangeReminder() {
        // TODO: 플랜 변경 예정일이 3일 후인 구독들을 조회하여 안내 메일 발송
        // 현재는 기본 구조만 구현
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime threeDaysLater = now.plusDays(3);

        // 실제 구현에서는 MyBatis 매퍼를 통해 3일 후 플랜 변경 예정 구독들을 조회
        // List<MembershipSubscription> upcomingChanges = membershipSubscriptionQueryMapper
        //     .findSubscriptionsWithPlanChangeInDays(threeDaysLater);

        // for (MembershipSubscription subscription : upcomingChanges) {
        //     sendPlanChangeReminderEmail(subscription.getUser(), subscription);
        // }
    }

    /**
     * 플랜 변경 예정 안내 메일 발송 (개별)
     */
    private void sendPlanChangeReminderEmail(User user, MembershipSubscription subscription) {
        if (user == null || user.getEmail() == null) return; // 수신자 확인

        SimpleMailMessage msg = new SimpleMailMessage(); // 텍스트 메일
        msg.setFrom(fromEmail); // 발신자
        msg.setTo(user.getEmail()); // 수신자
        msg.setSubject("[OTT] 멤버십 플랜 변경 예정 안내"); // 제목
        String planLabel = getPlanLabel(subscription != null ? subscription.getNextPlan() : null); // 플랜 라벨 계산
        msg.setText("안녕하세요, " + user.getName() + "님.\n\n" + "요청하신 멤버십 플랜 변경이 3일 후에 적용됩니다.\n"
                + "새로운 플랜: "
                + planLabel + "\n" + "월 요금: "
                + (subscription.getNextPlan() != null
                        ? subscription.getNextPlan().getPrice()
                        : "") + "원\n" + "적용일: "
                + subscription.getPlanChangeScheduledAt().toLocalDate() + "\n\n" + "변경을 취소하시려면 고객센터로 문의해주세요.\n\n"
                + "감사합니다."); // 본문
        send(msg); // 발송
    }

    /**
     * 결제 완료(영수증) 안내 메일 발송
     * - 결제 성공 이벤트 컨슈머가 호출하는 부수효과. 결제 트랜잭션과 분리되어 비동기로 처리된다.
     */
    public void sendPaymentReceipt(User user, String planCode, Long amount, LocalDateTime paidAt) {
        if (user == null || user.getEmail() == null) return; // 수신자 확인
        SimpleMailMessage msg = new SimpleMailMessage(); // 텍스트 메일
        msg.setFrom(fromEmail); // 발신자
        msg.setTo(user.getEmail()); // 수신자
        msg.setSubject("[OTT] 결제가 완료되었습니다"); // 제목
        msg.setText("안녕하세요, " + user.getName() + "님.\n\n" + "멤버십 결제가 정상적으로 완료되었습니다.\n"
                + "플랜: "
                + getPlanLabelFromCode(planCode) + "\n" + "결제 금액: "
                + (amount != null ? amount : 0) + "원\n" + (paidAt != null ? ("결제 일시: " + paidAt) : "")
                + "\n\n" + "이용해 주셔서 감사합니다."); // 본문
        send(msg); // 발송
    }

    /**
     * 멤버십 정기결제 재시작 알림 메일 발송
     */
    public void sendResumeNotification(User user, MembershipSubscription subscription) {
        if (user == null || user.getEmail() == null) return; // 수신자 확인

        SimpleMailMessage msg = new SimpleMailMessage(); // 텍스트 메일
        msg.setFrom(fromEmail); // 발신자
        msg.setTo(user.getEmail()); // 수신자
        msg.setSubject("[OTT] 멤버십 정기결제 재시작 안내"); // 제목
        String planLabel = getPlanLabel(subscription != null ? subscription.getMembershipPlan() : null); // 플랜 라벨 계산
        msg.setText("안녕하세요, " + user.getName() + "님.\n\n" + "멤버십 정기결제가 다시 시작되었습니다.\n"
                + "플랜: "
                + planLabel + "\n" + "다음 결제일: "
                + subscription.getNextBillingAt().toLocalDate() + "\n" + "멤버십이 자동으로 갱신됩니다.\n\n"
                + "감사합니다."); // 본문
        send(msg); // 발송
    }

    /**
     * 메일을 보낸다. 트랜잭션 안에서 불리면 커밋이 끝난 뒤에 보낸다.
     * - 트랜잭션 안에서 바로 보내면 SMTP 실패가 해지·연체 해지 같은 상태 변경을 통째로 롤백시키고,
     *   SMTP 가 응답하지 않는 동안 그 트랜잭션이 커넥션과 행 잠금을 쥔 채 기다린다(ARCHITECTURE 4절).
     * - 본문은 호출한 자리(트랜잭션 안)에서 이미 만들었으므로, 커밋 뒤에는 엔티티를 읽지 않는다.
     * - 커밋 뒤의 실패는 되돌릴 상태가 없으므로 ERROR 로 남기고 끝낸다. 롤백되면 보내지 않는다.
     * - 트랜잭션 밖(결제 이벤트 컨슈머의 영수증)에서는 바로 보내고 실패도 그대로 던진다. 컨슈머의 재시도가 그 예외에 기댄다.
     * - AnimeCacheService.evictAfterCommit 과 같은 방식이다.
     */
    private void send(SimpleMailMessage msg) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            mailSender.send(msg);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    mailSender.send(msg);
                } catch (Exception e) {
                    // 수신자 주소는 남기지 않는다(개인정보). 어떤 안내가 빠졌는지는 제목으로 안다.
                    log.error("커밋 뒤 안내 메일 발송 실패 - subject: {}", msg.getSubject(), e);
                }
            }
        });
    }

    /**
     * 플랜 코드 기준 라벨 정규화
     * - BASIC, PREMIUM, FREE 등 코드에 따라 사용자 표시명을 간결히 표기한다.
     * - 코드가 없거나 매칭되지 않으면 기존 name 을 반환한다.
     */
    /**
     * 결제 이벤트의 플랜 코드(BASIC_MONTHLY 등)를 사용자 표시명으로 변환
     * - 매칭되지 않으면 코드 원문을 그대로 표기한다.
     */
    private String getPlanLabelFromCode(String planCode) {
        if (planCode == null || planCode.isBlank()) return "";
        String normalized = planCode.trim().toUpperCase();
        if (normalized.contains("PREMIUM")) return "프리미엄 멤버십";
        if (normalized.contains("BASIC")) return "베이직 멤버십";
        return planCode;
    }

    private String getPlanLabel(MembershipPlan plan) {
        if (plan == null) return "";
        String code = plan.getCode();
        if (code == null || code.isBlank()) return plan.getName();
        String normalized = code.trim().toUpperCase();
        if (normalized.contains("PREMIUM")) return "Premium";
        if (normalized.contains("BASIC")) return "Basic";
        if (normalized.contains("FREE")) return "Free";
        if (normalized.contains("STANDARD")) return "Standard";
        return plan.getName();
    }
}
