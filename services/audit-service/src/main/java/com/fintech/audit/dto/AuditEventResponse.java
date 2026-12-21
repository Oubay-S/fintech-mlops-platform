package com.fintech.audit.dto;

import com.fintech.audit.domain.AuditEvent;

import java.time.Instant;
import java.util.UUID;

public record AuditEventResponse(
        UUID id,
        UUID eventId,
        Instant occurredAt,
        UUID actorId,
        String actorRole,
        String actorLabel,
        String action,
        String resourceType,
        String resourceId,
        String correlationId,
        String detailsJson,
        String prevHash,
        String hash,
        Instant createdAt
) {
    public static AuditEventResponse from(AuditEvent e) {
        return new AuditEventResponse(
                e.getId(),
                e.getEventId(),
                e.getOccurredAt(),
                e.getActorId(),
                e.getActorRole(),
                e.getActorLabel(),
                e.getAction(),
                e.getResourceType(),
                e.getResourceId(),
                e.getCorrelationId(),
                e.getDetailsJson(),
                e.getPrevHash(),
                e.getHash(),
                e.getCreatedAt()
        );
    }
}
