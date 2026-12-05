package com.fintech.transaction.dto;

import com.fintech.transaction.domain.TransferType;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;
import java.util.UUID;

public record CreateTransferRequest(
        @NotNull(message = "receiverId is mandatory")
        UUID receiverId,

        @NotNull(message = "amount is mandatory")
        @DecimalMin(value = "0.01", message = "Amount must be at least 0.01")
        @Digits(integer = 17, fraction = 2, message = "Amount can have at most 2 decimal places")
        BigDecimal amount,

        @NotNull(message = "type is mandatory (TRANSFER or CASH_OUT)")
        TransferType type
) {
}
