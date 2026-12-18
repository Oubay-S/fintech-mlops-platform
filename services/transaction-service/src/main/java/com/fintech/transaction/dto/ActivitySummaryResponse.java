package com.fintech.transaction.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

public record ActivitySummaryResponse(
        UUID userId,
        BigDecimal balance,
        BigDecimal heldAmount,
        long totalTransfersCount,
        List<TransferResponse> recentTransfers
) {
}
