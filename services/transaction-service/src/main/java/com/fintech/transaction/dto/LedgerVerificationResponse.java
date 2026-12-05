package com.fintech.transaction.dto;

import java.math.BigDecimal;
import java.util.List;

public record LedgerVerificationResponse(
        String status,
        BigDecimal totalBalances,
        BigDecimal totalTopups,
        List<String> violations
) {
    public static LedgerVerificationResponse valid(BigDecimal totalBalances, BigDecimal totalTopups) {
        return new LedgerVerificationResponse("VALID", totalBalances, totalTopups, List.of());
    }

    public static LedgerVerificationResponse violations(BigDecimal totalBalances, BigDecimal totalTopups, List<String> violations) {
        return new LedgerVerificationResponse("VIOLATIONS_DETECTED", totalBalances, totalTopups, violations);
    }
}
