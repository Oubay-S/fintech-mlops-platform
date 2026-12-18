package com.fintech.transaction.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentRequestCreatedEvent(
        UUID requestId,
        UUID requesterId,
        UUID payerId,
        BigDecimal amount,
        String note,
        Instant expiresAt,
        Instant occurredAt
) {
}
