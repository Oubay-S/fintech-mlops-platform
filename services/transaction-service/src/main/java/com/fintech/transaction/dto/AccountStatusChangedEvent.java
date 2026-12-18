package com.fintech.transaction.dto;

import java.time.Instant;
import java.util.UUID;

public record AccountStatusChangedEvent(
        UUID userId,
        String previousStatus,
        String newStatus,
        String reason,
        UUID adminId,
        Instant occurredAt
) {
}
