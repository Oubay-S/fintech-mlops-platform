package com.fintech.risk.service;

import com.fintech.risk.domain.DecisionReasonCode;
import com.fintech.risk.domain.RiskDecisionType;
import com.fintech.risk.dto.DecisionRequest;
import com.fintech.risk.dto.MlPredictResponse;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Pure, stateless decision policy engine enforcing Conception Plan V2.3 §11.7 rules in strict order:
 * <ol>
 *   <li><b>R1</b>: Sender or receiver not {@code ACTIVE}, or self-transfer → {@code REJECTED / ACCOUNT_RESTRICTED}</li>
 *   <li><b>R1b</b>: Unsupported type (not {@code TRANSFER}/{@code CASH_OUT}) — no ML call:
 *       ratio ≥ threshold → {@code PENDING_REVIEW / BALANCE_RATIO_HIGH}, otherwise {@code APPROVED / TYPE_NOT_SCORED}</li>
 *   <li><b>R2</b>: ML unavailable / timeout / circuit open / invalid response → {@code PENDING_REVIEW / SERVICE_DEGRADED} ({@code degraded=true})</li>
 *   <li><b>R3</b>: {@code prediction_set == {"fraud"}} → {@code REJECTED / MODEL_HIGH_RISK}</li>
 *   <li><b>R4</b>: {@code prediction_set == {"legit","fraud"}} or {@code {}} → {@code PENDING_REVIEW / MODEL_UNCERTAIN}</li>
 *   <li><b>R5</b>: {@code prediction_set == {"legit"}} and {@code amount / sender_old_balance >= threshold} → {@code PENDING_REVIEW / BALANCE_RATIO_HIGH}</li>
 *   <li><b>R6</b>: {@code prediction_set == {"legit"}} and ratio &lt; threshold (or R5 disabled) → {@code APPROVED / null}</li>
 * </ol>
 *
 * <p>Note: ML Serving's {@code action} field is strictly advisory and intentionally ignored here.
 */
public final class DecisionPolicyEvaluator {

    private static final Set<String> SCORED_TYPES = Set.of("TRANSFER", "CASH_OUT");

    private DecisionPolicyEvaluator() {
    }

    public record PolicyResult(
            RiskDecisionType decision,
            DecisionReasonCode reasonCode,
            boolean degraded,
            boolean scored,
            BigDecimal balanceRatio,
            String matchedRule
    ) {
    }

    /**
     * Evaluates pre-ML rules (R1 and R1b). Returns non-null if decided without calling ML Serving,
     * or {@code null} when the transfer must proceed to ML Serving.
     */
    public static PolicyResult evaluatePreMl(DecisionRequest request, BigDecimal reviewBalanceRatio) {
        BigDecimal ratio = computeBalanceRatio(request.amount(), request.senderOldBalance());

        // Rule R1: restricted/inactive accounts or self-transfer
        boolean selfTransfer = request.senderId() != null && request.senderId().equals(request.receiverId());
        boolean senderRestricted = request.senderStatus() != null && !"ACTIVE".equalsIgnoreCase(request.senderStatus());
        boolean receiverRestricted = request.receiverStatus() != null && !"ACTIVE".equalsIgnoreCase(request.receiverStatus());
        if (selfTransfer || senderRestricted || receiverRestricted) {
            return new PolicyResult(
                    RiskDecisionType.REJECTED,
                    DecisionReasonCode.ACCOUNT_RESTRICTED,
                    false,
                    false,
                    ratio,
                    "R1"
            );
        }

        // Rule R1b: unsupported transaction type (defensive; never calls ML)
        String normalizedType = request.type() != null ? request.type().trim().toUpperCase() : "";
        if (!SCORED_TYPES.contains(normalizedType)) {
            if (isNearDrainExact(request.amount(), request.senderOldBalance(), reviewBalanceRatio)) {
                return new PolicyResult(
                        RiskDecisionType.PENDING_REVIEW,
                        DecisionReasonCode.BALANCE_RATIO_HIGH,
                        false,
                        false,
                        ratio,
                        "R1b"
                );
            }
            return new PolicyResult(
                    RiskDecisionType.APPROVED,
                    DecisionReasonCode.TYPE_NOT_SCORED,
                    false,
                    false,
                    ratio,
                    "R1b"
            );
        }

        return null;
    }

    /**
     * Rule R2 fallback when ML Serving fails, times out, opens circuit, or returns an invalid payload.
     */
    public static PolicyResult degradedFallback(BigDecimal balanceRatio) {
        return new PolicyResult(
                RiskDecisionType.PENDING_REVIEW,
                DecisionReasonCode.SERVICE_DEGRADED,
                true,
                false,
                balanceRatio,
                "R2"
        );
    }

    /**
     * Evaluates post-ML rules (R3–R6) on a validated {@link MlPredictResponse}.
     * Uses exact cross-multiplication ({@code amount >= threshold * senderOldBalance}) for R5
     * so rounded 6-decimal display ratios never falsely cross the threshold.
     */
    public static PolicyResult evaluatePostMl(MlPredictResponse mlResponse,
                                              BigDecimal amount,
                                              BigDecimal senderOldBalance,
                                              BigDecimal balanceRatio,
                                              BigDecimal reviewBalanceRatio) {
        if (mlResponse == null || mlResponse.uncertainty() == null || mlResponse.uncertainty().predictionSet() == null) {
            return degradedFallback(balanceRatio);
        }

        List<String> normalizedList = mlResponse.uncertainty().predictionSet().stream()
                .map(s -> s.trim().toLowerCase())
                .toList();
        Set<String> predSet = normalizedList.stream().collect(Collectors.toSet());

        // Rule R3: confident fraud singleton {"fraud"}
        if (predSet.size() == 1 && predSet.contains("fraud")) {
            return new PolicyResult(
                    RiskDecisionType.REJECTED,
                    DecisionReasonCode.MODEL_HIGH_RISK,
                    false,
                    true,
                    balanceRatio,
                    "R3"
            );
        }

        // Rule R4: uncertain — ambiguous {"legit", "fraud"} or empty {}
        if (predSet.isEmpty() || predSet.size() == 2) {
            return new PolicyResult(
                    RiskDecisionType.PENDING_REVIEW,
                    DecisionReasonCode.MODEL_UNCERTAIN,
                    false,
                    true,
                    balanceRatio,
                    "R4"
            );
        }

        // Prediction set is strictly {"legit"}
        // Rule R5: near-drain rule (exact comparison to avoid rounding boundary errors)
        boolean nearDrain = (amount != null && senderOldBalance != null)
                ? isNearDrainExact(amount, senderOldBalance, reviewBalanceRatio)
                : isNearDrain(balanceRatio, reviewBalanceRatio);
        if (nearDrain) {
            return new PolicyResult(
                    RiskDecisionType.PENDING_REVIEW,
                    DecisionReasonCode.BALANCE_RATIO_HIGH,
                    false,
                    true,
                    balanceRatio,
                    "R5"
            );
        }

        // Rule R6: confident legit and below near-drain threshold (or R5 disabled)
        return new PolicyResult(
                RiskDecisionType.APPROVED,
                null,
                false,
                true,
                balanceRatio,
                "R6"
        );
    }

    /**
     * Backward-compatible overload comparing directly against a precomputed balance ratio.
     */
    public static PolicyResult evaluatePostMl(MlPredictResponse mlResponse,
                                              BigDecimal balanceRatio,
                                              BigDecimal reviewBalanceRatio) {
        return evaluatePostMl(mlResponse, null, null, balanceRatio, reviewBalanceRatio);
    }

    public static BigDecimal computeBalanceRatio(BigDecimal amount, BigDecimal senderOldBalance) {
        if (amount == null || senderOldBalance == null || senderOldBalance.compareTo(BigDecimal.ZERO) <= 0) {
            return null;
        }
        return amount.divide(senderOldBalance, 6, RoundingMode.HALF_UP);
    }

    /**
     * Computes integer review priority in [0, 1000] from balance ratio (highest balance ratio first, V2.3 §11.7).
     */
    public static int computePriority(BigDecimal balanceRatio, boolean degraded) {
        if (balanceRatio == null) {
            return degraded ? 500 : 100;
        }
        BigDecimal scaled = balanceRatio.multiply(BigDecimal.valueOf(1000))
                .setScale(0, RoundingMode.HALF_UP);
        if (scaled.compareTo(BigDecimal.ZERO) <= 0) {
            return 0;
        }
        if (scaled.compareTo(BigDecimal.valueOf(1000)) >= 0) {
            return 1000;
        }
        return scaled.intValue();
    }

    private static boolean isNearDrainExact(BigDecimal amount, BigDecimal senderOldBalance, BigDecimal reviewBalanceRatio) {
        if (reviewBalanceRatio == null || reviewBalanceRatio.compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }
        if (amount == null || senderOldBalance == null || senderOldBalance.compareTo(BigDecimal.ZERO) <= 0) {
            return false;
        }
        return amount.compareTo(reviewBalanceRatio.multiply(senderOldBalance)) >= 0;
    }

    private static boolean isNearDrain(BigDecimal balanceRatio, BigDecimal reviewBalanceRatio) {
        return reviewBalanceRatio != null
                && reviewBalanceRatio.compareTo(BigDecimal.ZERO) > 0
                && balanceRatio != null
                && balanceRatio.compareTo(reviewBalanceRatio) >= 0;
    }
}
