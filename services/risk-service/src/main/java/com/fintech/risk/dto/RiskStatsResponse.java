package com.fintech.risk.dto;

import java.util.Map;

public record RiskStatsResponse(
        long totalDecisions,
        long approvedCount,
        long rejectedCount,
        long pendingReviewCount,
        long scoredCount,
        long degradedCount,
        double reviewRate,
        double degradedRate,
        double uncertaintyRate,
        long openCases,
        long oldestOpenCaseAgeSeconds,
        String mlCircuitBreakerState,
        Map<String, Long> countsByReason
) {
}
