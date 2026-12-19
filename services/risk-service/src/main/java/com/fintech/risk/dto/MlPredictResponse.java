package com.fintech.risk.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.UUID;

/**
 * Frozen ML inference response contract matching {@code docs/api/ml-predict-openapi.yaml}
 * and {@code ml/serving/schemas.py}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MlPredictResponse(
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("request_id") UUID requestId,
        @JsonProperty("action") String action,
        @JsonProperty("fraud_probability") Double fraudProbability,
        @JsonProperty("uncertainty") UncertaintyEstimate uncertainty,
        @JsonProperty("model") ModelRef model,
        @JsonProperty("explanations") List<FeatureExplanation> explanations,
        @JsonProperty("inference_ms") Double inferenceMs
) {
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UncertaintyEstimate(
            @JsonProperty("method") String method,
            @JsonProperty("confidence_level") Double confidenceLevel,
            @JsonProperty("prediction_set") List<String> predictionSet,
            @JsonProperty("score") Double score
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ModelRef(
            @JsonProperty("name") String name,
            @JsonProperty("version") String version,
            @JsonProperty("stage") String stage,
            @JsonProperty("alias") String alias
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FeatureExplanation(
            @JsonProperty("feature") String feature,
            @JsonProperty("contribution") Double contribution
    ) {
    }
}
