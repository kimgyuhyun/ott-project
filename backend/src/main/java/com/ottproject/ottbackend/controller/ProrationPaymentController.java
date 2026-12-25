package com.ottproject.ottbackend.controller;

import com.ottproject.ottbackend.dto.PaymentCompleteRequestDto;
import com.ottproject.ottbackend.dto.ProrationPaymentRequestDto;
import com.ottproject.ottbackend.dto.ProrationQuoteResponseDto;
import com.ottproject.ottbackend.service.ProrationPaymentService;
import com.ottproject.ottbackend.util.SecurityUtil;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.http.HttpSession;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * ProrationPaymentController
 *
 * 큰 흐름
 * - 차액 결제 전용 컨트롤러로 일반 결제와 분리된 엔드포인트를 제공한다.
 * - 플랜 업그레이드 시 차액 결제 세션 생성 및 완료 처리를 담당한다.
 *
 * 엔드포인트 개요
 * - GET /api/payments/proration/calculate: 결제창에 뜰 차액 조회
 * - POST /api/payments/proration: 차액 결제 세션 생성
 * - POST /api/payments/proration/{paymentId}/complete: 차액 결제 완료 처리
 */
@RestController
@RequiredArgsConstructor
@RequestMapping
public class ProrationPaymentController {
    private final ProrationPaymentService prorationPaymentService;
    private final SecurityUtil securityUtil;

    @Operation(summary = "차액 조회", description = "지금 플랜을 올리면 결제할 차액을 돌려줍니다. 결제는 만들지 않습니다.")
    @ApiResponse(responseCode = "200", description = "조회 성공")
    @ApiResponse(responseCode = "400", description = "지금은 차액 결제를 할 수 없음: 유효한 구독 없음, 업그레이드 아님, 남은 기간 하루 미만, 정기결제 처리 중")
    @GetMapping("/api/payments/proration/calculate")
    public ResponseEntity<ProrationQuoteResponseDto> quoteProration(
            @RequestParam String planCode, HttpSession session) {
        Long userId = securityUtil.requireCurrentUserId(session);
        return ResponseEntity.ok(prorationPaymentService.quoteProration(userId, planCode));
    }

    @Operation(summary = "차액 결제 세션 생성", description = "플랜 업그레이드 시 차액 결제 세션을 생성합니다.")
    @ApiResponse(responseCode = "200", description = "세션 생성 성공")
    @ApiResponse(responseCode = "400", description = "잘못된 요청: 유효하지 않은 플랜, 차액 없음, 멱등키 누락·형식 오류")
    @ApiResponse(responseCode = "409", description = "쓸 수 없는 멱등키")
    @ApiResponse(responseCode = "422", description = "같은 멱등키에 다른 내용")
    @PostMapping("/api/payments/proration")
    public ResponseEntity<Map<String, Object>> createProrationCheckout(
            @RequestBody ProrationPaymentRequestDto request, HttpSession session) {
        Long userId = securityUtil.requireCurrentUserId(session);
        Map<String, Object> response = prorationPaymentService.createProrationCheckout(userId, request);
        return ResponseEntity.ok(response);
    }

    @Operation(summary = "차액 결제 완료 처리", description = "차액 결제 성공 시 플랜을 즉시 변경합니다. 이미 처리된 결제에 다시 요청하면 처리 결과만 돌려줍니다.")
    @ApiResponse(
            responseCode = "200",
            description = "결제 완료 처리 성공. 이미 대상 플랜 이상을 쓰고 있거나 유효한 구독이 없으면 success=false 이고 결제한 차액은 전액 환불된다")
    @ApiResponse(responseCode = "400", description = "잘못된 요청: 결제 검증 실패, 또는 실패·취소·사용자 환불로 끝난 결제")
    @ApiResponse(responseCode = "403", description = "본인의 결제가 아님")
    @ApiResponse(responseCode = "404", description = "결제를 찾을 수 없음")
    @PostMapping("/api/payments/proration/{paymentId}/complete")
    public ResponseEntity<Map<String, Object>> completeProrationPayment(
            @PathVariable Long paymentId,
            @RequestBody(required = false) PaymentCompleteRequestDto dto,
            HttpSession session) {
        Long userId = securityUtil.requireCurrentUserId(session);
        Map<String, Object> response =
                prorationPaymentService.completeProrationPayment(userId, paymentId, dto == null ? null : dto.impUid);
        return ResponseEntity.ok(response);
    }
}
