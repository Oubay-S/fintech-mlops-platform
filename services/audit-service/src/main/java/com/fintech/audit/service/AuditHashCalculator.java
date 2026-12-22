package com.fintech.audit.service;

import com.fintech.audit.domain.AuditEvent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Deterministic SHA-256 hash calculator for tamper-evident audit chain linking.
 */
public final class AuditHashCalculator {

    private AuditHashCalculator() {
    }

    public static String compute(String prevHash,
                                 UUID eventId,
                                 Instant occurredAt,
                                 UUID actorId,
                                 String actorRole,
                                 String actorLabel,
                                 String action,
                                 String resourceType,
                                 String resourceId,
                                 String correlationId,
                                 String detailsJson) {
        StringBuilder canonical = new StringBuilder(256);
        appendField(canonical, prevHash);
        appendField(canonical, eventId);
        appendField(canonical, occurredAt);
        appendField(canonical, actorId);
        appendField(canonical, actorRole);
        appendField(canonical, actorLabel);
        appendField(canonical, action);
        appendField(canonical, resourceType);
        appendField(canonical, resourceId);
        appendField(canonical, correlationId);
        appendField(canonical, detailsJson);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(canonical.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    public static String compute(AuditEvent event) {
        return compute(
                event.getPrevHash(),
                event.getEventId(),
                event.getOccurredAt(),
                event.getActorId(),
                event.getActorRole(),
                event.getActorLabel(),
                event.getAction(),
                event.getResourceType(),
                event.getResourceId(),
                event.getCorrelationId(),
                event.getDetailsJson()
        );
    }

    /**
     * Length-prefixed encoding that distinguishes null from empty string and prevents delimiter collisions.
     */
    private static void appendField(StringBuilder out, Object value) {
        if (value == null) {
            out.append("-1;");
            return;
        }
        String text = value.toString();
        int byteLen = text.getBytes(StandardCharsets.UTF_8).length;
        out.append(byteLen).append(':').append(text).append(';');
    }
}
