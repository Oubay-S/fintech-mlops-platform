package com.fintech.risk.dto;

import java.util.UUID;

/**
 * Payload sent to transaction-service {@code POST /internal/transfers/{id}/review-outcome}.
 */
public record ReviewOutcomePayload(
        String outcome,
        UUID caseId
) {
}
