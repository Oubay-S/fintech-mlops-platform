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
        String canonical = String.join("\n",
                safe(prevHash),
                safe(eventId),
                safe(occurredAt),
                safe(actorId),
                safe(actorRole),
                safe(actorLabel),
                safe(action),
                safe(resourceType),
                safe(resourceId),
                safe(correlationId),
                safe(detailsJson)
        );
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(canonical.getBytes(StandardCharsets.UTF_8));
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

    private static String safe(Object value) {
        return value == null ? "" : value.toString();
    }
}
