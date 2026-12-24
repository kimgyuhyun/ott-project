package com.ottproject.ottbackend.service;

import com.ottproject.ottbackend.repository.PaidPlaybackRepository;
import com.ottproject.ottbackend.repository.PaymentRepository;
import com.ottproject.ottbackend.repository.UserRepository;
import java.time.LocalDateTime;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * 유료 회차 재생 기록 — 환불 판정(PaymentCommandService.claimRefund)이 "결제 뒤 재생했는가"를 이 기록으로 본다.
 */
@Service
@RequiredArgsConstructor
public class PaidPlaybackService {
    private final PaidPlaybackRepository paidPlaybackRepository;
    private final PaymentRepository paymentRepository;
    private final UserRepository userRepository; // 락 대기 상한 설정용
    private final MembershipEligibilityService membershipEligibilityService;

    /**
     * 재생 주소를 돌려주기 직전에 부른다. 무료 회차면 아무것도 남기지 않는다.
     *
     * - 실패하면 예외를 그대로 던져 주소를 주지 않는다. 기록 없이 주소가 나가면 본 뒤에도 환불된다. 권한 확인이
     *   바로 앞에서 같은 DB 를 읽으므로, 재생이 새로 의존하게 되는 것은 없다.
     * - 환불 요청과 같은 행을 잠근다. 이쪽이 먼저면 환불이 거절되고, 환불이 먼저면 여기서 거절한다. 거절하면
     *   기록도 롤백되어 시청으로 세지 않는다.
     */
    @Transactional
    public void record(Long userId, Long episodeId) {
        userRepository.limitLockWait("5s");
        if (paidPlaybackRepository.recordPlayed(userId, episodeId, LocalDateTime.now()) == 0) {
            return;
        }
        if (paymentRepository.existsRefundInProgress(userId, PaymentCommandService.REFUND_KEY_PURPOSE)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "환불을 처리하고 있어 4화 이상을 재생할 수 없습니다.");
        }
        // 앞선 권한 확인과 이 락 사이에 환불이 끝났을 수 있다. 진행 중인 환불을 본 뒤에 확인해야 그 틈이 남지 않는다.
        if (!membershipEligibilityService.isMember(userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "재생 권한이 없습니다.");
        }
    }
}
