package com.fintech.transaction.dto;

import java.time.Instant;
import java.util.UUID;

public record PaymentRequestDeclinedEvent(
        UUID requestId,
        UUID requesterId,
        UUID payerId,
        Instant occurredAt
) {
}
