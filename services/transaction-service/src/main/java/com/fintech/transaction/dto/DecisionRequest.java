package com.fintech.transaction.dto;

import java.math.BigDecimal;
import java.util.UUID;

public record DecisionRequest(
        UUID transferId,
        UUID senderId,
        UUID receiverId,
        BigDecimal amount,
        String type,
        BigDecimal senderOldBalance,
        BigDecimal senderNewBalance,
        BigDecimal receiverOldBalance,
        BigDecimal receiverNewBalance
) {
}
