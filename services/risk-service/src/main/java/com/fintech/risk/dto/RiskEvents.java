package com.fintech.risk.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Domain event payloads emitted to {@code outbox} table in schema {@code risk}
 * (RabbitMQ topic exchange {@code fintech.events}).
 */
public final class RiskEvents {

    private RiskEvents() {
    }

    public record DecisionMadeEvent(
            UUID decisionId,
            UUID transferId,
            UUID senderId,
            UUID receiverId,
            BigDecimal amount,
            String transferType,
            String decision,
            String reasonCode,
            boolean degraded,
            boolean scored,
            String modelVersion,
            String policyVersion,
            Instant occurredAt
    ) {
    }

    public record NewCaseOpenedEvent(
            UUID caseId,
            UUID decisionId,
            UUID transferId,
            UUID senderId,
            UUID receiverId,
            BigDecimal amount,
            int priority,
            String reasonCode,
            Instant deadline,
            Instant occurredAt
    ) {
    }

    public record CaseViewedEvent(
            UUID caseId,
            UUID transferId,
            UUID analystId,
            Instant occurredAt
    ) {
    }

    public record ReviewDecisionMadeEvent(
            UUID caseId,
            UUID transferId,
            UUID senderId,
            UUID receiverId,
            UUID analystId,
            String resolution,
            String reason,
            Instant occurredAt
    ) {
    }

    public record CaseExpiredEvent(
            UUID caseId,
            UUID transferId,
            UUID senderId,
            UUID receiverId,
            Instant expiredAt
    ) {
    }
}
