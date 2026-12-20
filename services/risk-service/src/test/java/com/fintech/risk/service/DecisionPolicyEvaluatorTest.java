package com.fintech.risk.service;

import com.fintech.risk.domain.DecisionReasonCode;
import com.fintech.risk.domain.RiskDecisionType;
import com.fintech.risk.dto.DecisionRequest;
import com.fintech.risk.dto.MlPredictResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DecisionPolicyEvaluatorTest {

    private static final BigDecimal DEFAULT_RATIO = new BigDecimal("0.8");

    @ParameterizedTest(name = "R1: sender={0}, receiver={1}, sameUser={2} -> REJECTED/ACCOUNT_RESTRICTED")
    @CsvSource({
            "BLOCKED, ACTIVE, false",
            "ACTIVE, SUSPENDED, false",
            "SUSPENDED, BLOCKED, false",
            "ACTIVE, ACTIVE, true"
    })
    void testRuleR1PreMlRejection(String senderStatus, String receiverStatus, boolean sameUser) {
        UUID sender = UUID.randomUUID();
        UUID receiver = sameUser ? sender : UUID.randomUUID();
        DecisionRequest req = new DecisionRequest(
                UUID.randomUUID(), sender, receiver,
                new BigDecimal("100.00"), "TRANSFER",
                new BigDecimal("1000.00"), new BigDecimal("900.00"),
                new BigDecimal("500.00"), new BigDecimal("600.00"),
                senderStatus, receiverStatus
        );

        DecisionPolicyEvaluator.PolicyResult result = DecisionPolicyEvaluator.evaluatePreMl(req, DEFAULT_RATIO);

        assertThat(result).isNotNull();
        assertThat(result.matchedRule()).isEqualTo("R1");
        assertThat(result.decision()).isEqualTo(RiskDecisionType.REJECTED);
        assertThat(result.reasonCode()).isEqualTo(DecisionReasonCode.ACCOUNT_RESTRICTED);
        assertThat(result.degraded()).isFalse();
        assertThat(result.scored()).isFalse();
    }

    @ParameterizedTest(name = "R1b: type={0}, amount={1}, senderOld={2} -> {3}/{4}")
    @CsvSource({
            "PAYMENT, 100.00, 1000.00, APPROVED, TYPE_NOT_SCORED",
            "CASH_IN, 500.00, 1000.00, APPROVED, TYPE_NOT_SCORED",
            "DEBIT, 800.00, 1000.00, PENDING_REVIEW, BALANCE_RATIO_HIGH",
            "PAYMENT, 900.00, 1000.00, PENDING_REVIEW, BALANCE_RATIO_HIGH"
    })
    void testRuleR1bUnsupportedTypes(String type, String amount, String senderOld,
                                     RiskDecisionType expectedDecision, DecisionReasonCode expectedReason) {
        DecisionRequest req = new DecisionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal(amount), type,
                new BigDecimal(senderOld), new BigDecimal("100.00"),
                new BigDecimal("0.00"), new BigDecimal(amount),
                "ACTIVE", "ACTIVE"
        );

        DecisionPolicyEvaluator.PolicyResult result = DecisionPolicyEvaluator.evaluatePreMl(req, DEFAULT_RATIO);

        assertThat(result).isNotNull();
        assertThat(result.matchedRule()).isEqualTo("R1b");
        assertThat(result.decision()).isEqualTo(expectedDecision);
        assertThat(result.reasonCode()).isEqualTo(expectedReason);
        assertThat(result.scored()).isFalse();
    }

    @ParameterizedTest(name = "Supported type {0} proceeds to ML")
    @CsvSource({"TRANSFER", "CASH_OUT", "transfer", "cash_out"})
    void testSupportedTypesProceedToMl(String type) {
        DecisionRequest req = new DecisionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("100.00"), type,
                new BigDecimal("1000.00"), new BigDecimal("900.00"),
                new BigDecimal("0.00"), new BigDecimal("100.00")
        );

        assertThat(DecisionPolicyEvaluator.evaluatePreMl(req, DEFAULT_RATIO)).isNull();
    }

    @Test
    @DisplayName("R2 fallback produces PENDING_REVIEW / SERVICE_DEGRADED with degraded=true and scored=false")
    void testRuleR2Fallback() {
        DecisionPolicyEvaluator.PolicyResult result =
                DecisionPolicyEvaluator.degradedFallback(new BigDecimal("0.250000"));

        assertThat(result.matchedRule()).isEqualTo("R2");
        assertThat(result.decision()).isEqualTo(RiskDecisionType.PENDING_REVIEW);
        assertThat(result.reasonCode()).isEqualTo(DecisionReasonCode.SERVICE_DEGRADED);
        assertThat(result.degraded()).isTrue();
        assertThat(result.scored()).isFalse();
    }

    @ParameterizedTest(name = "Post-ML: set={0}, advisory={1}, ratio={2}, threshold={3} -> {4} ({5}/{6})")
    @CsvSource({
            "fraud, ALLOW, 0.10, 0.8, R3, REJECTED, MODEL_HIGH_RISK",
            "fraud, BLOCK, 1.00, 0.8, R3, REJECTED, MODEL_HIGH_RISK",
            "legit|fraud, ALLOW, 0.10, 0.8, R4, PENDING_REVIEW, MODEL_UNCERTAIN",
            "empty, ALLOW, 0.60, 0.8, R4, PENDING_REVIEW, MODEL_UNCERTAIN",
            "legit, ALLOW, 0.80, 0.8, R5, PENDING_REVIEW, BALANCE_RATIO_HIGH",
            "legit, ALLOW, 0.85, 0.8, R5, PENDING_REVIEW, BALANCE_RATIO_HIGH",
            "legit, HUMAN_REVIEW, 0.20, 0.8, R6, APPROVED, none",
            "legit, ALLOW, 0.799999, 0.8, R6, APPROVED, none",
            "legit, ALLOW, 0.95, '', R6, APPROVED, none"
    })
    void testPostMlTableDriven(String predSetSpec,
                               String advisoryAction,
                               String ratioStr,
                               String thresholdStr,
                               String expectedRule,
                               RiskDecisionType expectedDecision,
                               String expectedReason) {
        List<String> predictionSet = "empty".equals(predSetSpec)
                ? List.of()
                : List.of(predSetSpec.split("\\|"));
        BigDecimal ratio = new BigDecimal(ratioStr);
        BigDecimal threshold = thresholdStr.isBlank() ? null : new BigDecimal(thresholdStr);

        MlPredictResponse mlResponse = new MlPredictResponse(
                "1.0",
                UUID.randomUUID(),
                advisoryAction,
                0.15,
                new MlPredictResponse.UncertaintyEstimate("mondrian_conformal", 0.99, predictionSet, 0.05),
                new MlPredictResponse.ModelRef("fraud-detector", "1", "Production", "production"),
                List.of(),
                5.2
        );

        DecisionPolicyEvaluator.PolicyResult result =
                DecisionPolicyEvaluator.evaluatePostMl(mlResponse, ratio, threshold);

        assertThat(result.matchedRule()).isEqualTo(expectedRule);
        assertThat(result.decision()).isEqualTo(expectedDecision);
        if ("none".equals(expectedReason)) {
            assertThat(result.reasonCode()).isNull();
        } else {
            assertThat(result.reasonCode()).isEqualTo(DecisionReasonCode.valueOf(expectedReason));
        }
        assertThat(result.scored()).isTrue();
        assertThat(result.degraded()).isFalse();
    }

    @Test
    @DisplayName("Zero sender_old_balance safely yields null ratio without ArithmeticException")
    void testZeroBalanceRatioSafe() {
        assertThat(DecisionPolicyEvaluator.computeBalanceRatio(new BigDecimal("100.00"), BigDecimal.ZERO)).isNull();
        assertThat(DecisionPolicyEvaluator.computePriority(null, true)).isEqualTo(500);
        assertThat(DecisionPolicyEvaluator.computePriority(new BigDecimal("0.85"), false)).isEqualTo(850);
        assertThat(DecisionPolicyEvaluator.computePriority(new BigDecimal("1.50"), false)).isEqualTo(1000);
        assertThat(DecisionPolicyEvaluator.computePriority(new BigDecimal("99999999.00"), false)).isEqualTo(1000);
    }

    @Test
    @DisplayName("R5 uses exact amount >= threshold * senderOldBalance so 0.7999995 is NOT rounded up to 0.8")
    void testRuleR5ExactComparisonAvoidsRoundingUp() {
        BigDecimal amount = new BigDecimal("799999.50");
        BigDecimal senderOld = new BigDecimal("1000000.00");
        BigDecimal roundedRatio = DecisionPolicyEvaluator.computeBalanceRatio(amount, senderOld);
        assertThat(roundedRatio).isEqualByComparingTo("0.800000");

        MlPredictResponse legitResp = new MlPredictResponse(
                "1.0", UUID.randomUUID(), "ALLOW", 0.001,
                new MlPredictResponse.UncertaintyEstimate("mondrian_conformal", 0.99, List.of("legit"), 0.001),
                new MlPredictResponse.ModelRef("fraud-detector", "1", "Production", "production"),
                List.of(), 3.0
        );

        DecisionPolicyEvaluator.PolicyResult result = DecisionPolicyEvaluator.evaluatePostMl(
                legitResp, amount, senderOld, roundedRatio, DEFAULT_RATIO
        );
        assertThat(result.matchedRule()).isEqualTo("R6");
        assertThat(result.decision()).isEqualTo(RiskDecisionType.APPROVED);
        assertThat(result.reasonCode()).isNull();
    }
}
