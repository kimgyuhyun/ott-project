package com.ottproject.ottbackend.dto;

/**
 * 차액 결제 금액 조회 응답
 *
 * @param amount 지금 차액 결제를 시작하면 결제창에 뜰 금액(원)
 */
public record ProrationQuoteResponseDto(long amount) {}
