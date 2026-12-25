package com.ottproject.ottbackend.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.ottproject.ottbackend.dto.ProrationQuoteResponseDto;
import com.ottproject.ottbackend.exception.GlobalExceptionHandler;
import com.ottproject.ottbackend.service.ProrationPaymentService;
import com.ottproject.ottbackend.util.SecurityUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

/** 차액 조회 API 의 응답 모양. 화면이 amount 와 message 를 그대로 보여 준다. */
@ExtendWith(MockitoExtension.class)
class ProrationQuoteBoundaryTest {

    private static final String URL = "/api/payments/proration/calculate";

    @Mock
    private ProrationPaymentService prorationPaymentService;

    @Mock
    private SecurityUtil securityUtil;

    @InjectMocks
    private ProrationPaymentController controller;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("로그인한 사용자의 차액을 돌려준다")
    void returnsAmountOfCurrentUser() throws Exception {
        given(securityUtil.requireCurrentUserId(any())).willReturn(7L);
        given(prorationPaymentService.quoteProration(7L, "PREMIUM")).willReturn(new ProrationQuoteResponseDto(1660L));

        mvc.perform(get(URL).param("planCode", "PREMIUM"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.amount").value(1660));
    }

    @Test
    @DisplayName("차액 결제를 할 수 없으면 400 과 이유를 준다")
    void returnsReason() throws Exception {
        given(securityUtil.requireCurrentUserId(any())).willReturn(7L);
        given(prorationPaymentService.quoteProration(7L, "PREMIUM"))
                .willThrow(new ResponseStatusException(HttpStatus.BAD_REQUEST, "지금은 플랜을 올릴 수 없습니다."));

        mvc.perform(get(URL).param("planCode", "PREMIUM"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("지금은 플랜을 올릴 수 없습니다."));
    }

    @Test
    @DisplayName("로그인하지 않았으면 401 이다")
    void requiresLogin() throws Exception {
        given(securityUtil.requireCurrentUserId(any()))
                .willThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다."));

        mvc.perform(get(URL).param("planCode", "PREMIUM")).andExpect(status().isUnauthorized());
    }
}
