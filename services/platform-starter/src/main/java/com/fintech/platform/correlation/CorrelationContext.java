package com.fintech.platform.correlation;

import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Utility helper to conveniently access or set the current correlation ID and hashed user ID in MDC.
 */
public final class CorrelationContext {

    public static final String USER_ID_MDC_KEY = "userId";

    private CorrelationContext() {
    }

    public static String getCorrelationId() {
        return MDC.get(CorrelationIdFilter.MDC_KEY);
    }

    public static void setCorrelationId(String correlationId) {
        if (correlationId != null) {
            MDC.put(CorrelationIdFilter.MDC_KEY, correlationId);
        }
    }

    public static void setHashedUserId(String rawUserId) {
        if (rawUserId != null && !rawUserId.isBlank()) {
            MDC.put(USER_ID_MDC_KEY, hashUserId(rawUserId));
        }
    }

    /**
     * Deterministically hashes a user identifier with SHA-256 and returns the first 16 hex chars
     * so logs stay correlatable without exposing raw user IDs or PII.
     */
    public static String hashUserId(String rawUserId) {
        if (rawUserId == null || rawUserId.isBlank()) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(rawUserId.trim().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static void clear() {
        MDC.remove(CorrelationIdFilter.MDC_KEY);
        MDC.remove(USER_ID_MDC_KEY);
    }
}

