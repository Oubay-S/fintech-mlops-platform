package com.fintech.risk.dto;

import com.fintech.risk.domain.Decision;

import java.util.UUID;

/**
 * Matches {@code com.fintech.transaction.dto.DecisionResponse} returned from {@code POST /internal/decisions}.
 */
public record DecisionResponse(
        String decision,
        String reasonCode,
        boolean degraded,
        UUID decisionId
) {
    public static DecisionResponse from(Decision entity) {
        return new DecisionResponse(
                entity.getDecision().name(),
                entity.getReasonCode() != null ? entity.getReasonCode().name() : null,
                entity.isDegraded(),
                entity.getId()
        );
    }
}
