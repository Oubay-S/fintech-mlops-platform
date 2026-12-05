package com.fintech.transaction.dto;

import java.time.Instant;
import java.util.UUID;

public record PaymentRequestCancelledEvent(
        UUID requestId,
        UUID requesterId,
        UUID payerId,
        Instant occurredAt
) {
}
