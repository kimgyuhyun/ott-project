package com.ottproject.ottbackend.util;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * HlsSignedUrlUtil
 *
 * 큰 흐름
 * - HMAC-SHA256 서명값(sig)과 만료 시각(e)을 생성한다.
 *
 * 메서드 개요
 * - generateSignature: HMAC-SHA256(secret, expires + "\n" + uriPath) → URL-safe Base64(무패딩)
 * - defaultExpiryFromNowSeconds: 현재 시각 기준 TTL초 뒤 만료 epoch 반환
 */
public final class HlsSignedUrlUtil { // HLS 서명 유틸리티
    private HlsSignedUrlUtil() {} // 인스턴스화 방지

    /**
     * HMAC-SHA256 서명값(sig) 생성
     * - 포맷: HMAC-SHA256(secret, expires + "\n" + uriPath) → URL-safe Base64(무패딩)
     */
    public static String generateSignature(String uriPath, long expiresEpochSeconds, String secret) {
        String data = expiresEpochSeconds + "\n" + uriPath;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 signing failed", e);
        }
    }

    /**
     * 현재 시각 기준 TTL초 뒤 만료 시각(epoch seconds) 계산
     */
    public static long defaultExpiryFromNowSeconds(long ttlSeconds) {
        return Instant.now().getEpochSecond() + Math.max(1, ttlSeconds); // 최소 1초 보장
    }
}
