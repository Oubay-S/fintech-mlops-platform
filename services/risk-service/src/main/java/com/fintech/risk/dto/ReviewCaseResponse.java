package com.fintech.risk.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fintech.risk.domain.Decision;
import com.fintech.risk.domain.ReviewCase;
import com.fintech.risk.domain.ReviewCaseStatus;
import com.fintech.risk.domain.ReviewResolution;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Staff-only view of a review case (accessible to ANALYST and ADMIN only — never exposed to customers).
 */
public record ReviewCaseResponse(
        UUID id,
        UUID decisionId,
        UUID transferId,
        UUID senderId,
        UUID receiverId,
        BigDecimal amount,
        String transferType,
        ReviewCaseStatus status,
        int priority,
        boolean snapshotPartial,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        JsonNode snapshot,
        DecisionSummary decision,
        UUID claimedBy,
        Instant claimedAt,
        Instant deadline,
        UUID resolvedBy,
        ReviewResolution resolution,
        String resolutionReason,
        Instant resolvedAt,
        Instant createdAt,
        Instant updatedAt
) {
    public record DecisionSummary(
            UUID id,
            String decision,
            String reasonCode,
            boolean degraded,
            boolean scored,
            BigDecimal balanceRatio,
            BigDecimal mlProbability,
            BigDecimal mlUncertainty,
            String mlPredictionSet,
            String mlModelName,
            String mlModelVersion,
            BigDecimal mlInferenceMs,
            String policyVersion
    ) {
        public static DecisionSummary from(Decision d) {
            if (d == null) {
                return null;
            }
            return new DecisionSummary(
                    d.getId(),
                    d.getDecision().name(),
                    d.getReasonCode() != null ? d.getReasonCode().name() : null,
                    d.isDegraded(),
                    d.isScored(),
                    d.getBalanceRatio(),
                    d.getMlProbability(),
                    d.getMlUncertainty(),
                    d.getMlPredictionSet(),
                    d.getMlModelName(),
                    d.getMlModelVersion(),
                    d.getMlInferenceMs(),
                    d.getPolicyVersion()
            );
        }
    }

    public static ReviewCaseResponse from(ReviewCase rc, JsonNode snapshotNode) {
        return new ReviewCaseResponse(
                rc.getId(),
                rc.getDecision() != null ? rc.getDecision().getId() : null,
                rc.getTransferId(),
                rc.getSenderId(),
                rc.getReceiverId(),
                rc.getAmount(),
                rc.getTransferType(),
                rc.getStatus(),
                rc.getPriority(),
                rc.isSnapshotPartial(),
                snapshotNode,
                DecisionSummary.from(rc.getDecision()),
                rc.getClaimedBy(),
                rc.getClaimedAt(),
                rc.getDeadline(),
                rc.getResolvedBy(),
                rc.getResolution(),
                rc.getResolutionReason(),
                rc.getResolvedAt(),
                rc.getCreatedAt(),
                rc.getUpdatedAt()
        );
    }
}
