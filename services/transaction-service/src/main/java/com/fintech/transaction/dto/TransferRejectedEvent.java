package com.fintech.transaction.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record TransferRejectedEvent(
        UUID transferId,
        UUID senderId,
        UUID receiverId,
        BigDecimal amount,
        String type,
        String rejectionReason,
        Instant occurredAt
) {
}
