package com.fintech.transaction.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record TransferSentToReviewEvent(
        UUID transferId,
        UUID senderId,
        UUID receiverId,
        BigDecimal amount,
        String type,
        UUID decisionId,
        boolean degraded,
        Instant occurredAt
) {
}
