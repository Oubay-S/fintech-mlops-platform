package com.fintech.risk.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Matches {@code com.fintech.transaction.dto.DecisionRequest} sent to {@code POST /internal/decisions}.
 * Optional {@code senderStatus} and {@code receiverStatus} default to {@code ACTIVE} when omitted
 * so existing 9-field payloads from transaction-service remain 100% compatible.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DecisionRequest(
        @NotNull UUID transferId,
        @NotNull UUID senderId,
        @NotNull UUID receiverId,
        @NotNull @Positive @Digits(integer = 17, fraction = 2) BigDecimal amount,
        @NotBlank String type,
        @NotNull @PositiveOrZero BigDecimal senderOldBalance,
        @NotNull @PositiveOrZero BigDecimal senderNewBalance,
        @NotNull @PositiveOrZero BigDecimal receiverOldBalance,
        @NotNull @PositiveOrZero BigDecimal receiverNewBalance,
        String senderStatus,
        String receiverStatus
) {
    public DecisionRequest(UUID transferId,
                           UUID senderId,
                           UUID receiverId,
                           BigDecimal amount,
                           String type,
                           BigDecimal senderOldBalance,
                           BigDecimal senderNewBalance,
                           BigDecimal receiverOldBalance,
                           BigDecimal receiverNewBalance) {
        this(transferId, senderId, receiverId, amount, type,
                senderOldBalance, senderNewBalance, receiverOldBalance, receiverNewBalance,
                null, null);
    }
}
