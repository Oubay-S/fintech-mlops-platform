package com.fintech.transaction.dto;

import com.fintech.transaction.domain.LedgerEntry;
import com.fintech.transaction.domain.LedgerEntryType;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record LedgerEntryResponse(
        UUID id,
        UUID walletId,
        UUID transferId,
        LedgerEntryType type,
        BigDecimal amount,
        BigDecimal balanceAfter,
        BigDecimal heldAfter,
        Instant createdAt
) {
    public static LedgerEntryResponse from(LedgerEntry entry) {
        return new LedgerEntryResponse(
                entry.getId(),
                entry.getWallet().getId(),
                entry.getTransferId(),
                entry.getType(),
                entry.getAmount(),
                entry.getBalanceAfter(),
                entry.getHeldAfter(),
                entry.getCreatedAt()
        );
    }
}
