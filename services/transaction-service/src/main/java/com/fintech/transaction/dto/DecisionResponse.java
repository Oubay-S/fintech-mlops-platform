package com.fintech.transaction.dto;

import java.util.UUID;

public record DecisionResponse(
        String decision,
        String reasonCode,
        boolean degraded,
        UUID decisionId
) {
}
