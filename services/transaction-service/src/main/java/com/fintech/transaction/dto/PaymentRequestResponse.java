package com.fintech.transaction.dto;

import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record PaymentRequestResponse(
        UUID id,
        UUID requesterId,
        UUID payerId,
        BigDecimal amount,
        String note,
        PaymentRequestStatus status,
        UUID transferId,
        Instant expiresAt,
        Instant serverTime,
        Instant createdAt
) {
    public static PaymentRequestResponse from(PaymentRequest req, Instant serverTime) {
        return new PaymentRequestResponse(
                req.getId(),
                req.getRequesterId(),
                req.getPayerId(),
                req.getAmount(),
                req.getNote(),
                req.getStatus(),
                req.getTransferId(),
                req.getExpiresAt(),
                serverTime != null ? serverTime : Instant.now(),
                req.getCreatedAt()
        );
    }
}
