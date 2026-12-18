package com.fintech.transaction.dto;

import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.domain.TransferStatus;
import com.fintech.transaction.domain.TransferType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record TransferResponse(
        UUID id,
        UUID senderId,
        UUID receiverId,
        BigDecimal amount,
        TransferType type,
        TransferStatus status,
        String message,
        Instant createdAt
) {
    public static TransferResponse from(Transfer transfer) {
        String safeMessage = switch (transfer.getStatus()) {
            case COMPLETED -> "Transfer completed.";
            case PENDING_REVIEW -> "Your transfer is under security review. You'll be notified, usually within 24 hours. Funds are reserved.";
            case REJECTED -> "This transfer was declined for security reasons.";
            case PROCESSING -> "Transfer is being processed.";
        };

        return new TransferResponse(
                transfer.getId(),
                transfer.getSenderId(),
                transfer.getReceiverId(),
                transfer.getAmount(),
                transfer.getType(),
                transfer.getStatus(),
                safeMessage,
                transfer.getCreatedAt()
        );
    }
}
