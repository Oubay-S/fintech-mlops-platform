package com.fintech.risk.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * Frozen ML inference request contract matching {@code docs/api/ml-predict-openapi.yaml}
 * and {@code ml/serving/schemas.py} ({@code extra="forbid"}).
 *
 * <p>Contains strictly the 6 PaySim contract features — derived features are computed internally
 * by FastAPI ML Serving to guarantee zero training-serving skew.
 */
public record MlPredictRequest(
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("request_id") UUID requestId,
        @JsonProperty("features") TransactionFeatures features
) {
    public record TransactionFeatures(
            @JsonProperty("type") String type,
            @JsonProperty("amount") BigDecimal amount,
            @JsonProperty("sender_old_balance") BigDecimal senderOldBalance,
            @JsonProperty("sender_new_balance") BigDecimal senderNewBalance,
            @JsonProperty("receiver_old_balance") BigDecimal receiverOldBalance,
            @JsonProperty("receiver_new_balance") BigDecimal receiverNewBalance
    ) {
    }
}
