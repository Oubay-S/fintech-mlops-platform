package com.fintech.transaction.dto;

import com.fintech.transaction.domain.AccountKind;
import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.domain.Wallet;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record WalletResponse(
        UUID walletId,
        UUID userId,
        BigDecimal balance,
        BigDecimal heldAmount,
        BigDecimal availableBalance,
        AccountStatus status,
        AccountKind kind,
        String ownerDisplayName,
        Instant updatedAt
) {
    public static WalletResponse from(Wallet wallet) {
        return new WalletResponse(
                wallet.getId(),
                wallet.getUserId(),
                wallet.getBalance(),
                wallet.getHeldAmount(),
                wallet.getAvailableBalance(),
                wallet.getOwnerStatus(),
                wallet.getOwnerKind(),
                wallet.getOwnerDisplayName(),
                wallet.getUpdatedAt()
        );
    }
}
