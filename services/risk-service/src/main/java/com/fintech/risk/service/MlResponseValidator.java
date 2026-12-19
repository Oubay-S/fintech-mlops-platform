package com.fintech.risk.service;

import com.fintech.risk.dto.MlPredictResponse;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Validates responses from FastAPI ML Serving against the frozen contract
 * (Conception Plan V2.3 §17.2 and §17.3).
 *
 * <p>Any violation triggers Rule R2 ({@code PENDING_REVIEW}, {@code SERVICE_DEGRADED}, {@code degraded=true}).
 */
public final class MlResponseValidator {

    private static final Pattern SUPPORTED_SCHEMA_VERSION = Pattern.compile("^1\\.[0-9]+$");
    private static final Set<String> VALID_LABELS = Set.of("legit", "fraud");

    private MlResponseValidator() {
    }

    public static void validate(MlPredictResponse response, UUID expectedRequestId) {
        if (response == null) {
            throw new InvalidMlResponseException("ML response body is null");
        }
        if (response.schemaVersion() == null || !SUPPORTED_SCHEMA_VERSION.matcher(response.schemaVersion()).matches()) {
            throw new InvalidMlResponseException("Unsupported or missing ML schema_version: " + response.schemaVersion());
        }
        if (response.requestId() == null || !response.requestId().equals(expectedRequestId)) {
            throw new InvalidMlResponseException(
                    "Mismatched ML request_id: expected " + expectedRequestId + " but got " + response.requestId()
            );
        }

        Double prob = response.fraudProbability();
        if (prob == null || !Double.isFinite(prob) || prob < 0.0 || prob > 1.0) {
            throw new InvalidMlResponseException("Invalid fraud_probability: " + prob);
        }

        MlPredictResponse.UncertaintyEstimate uncertainty = response.uncertainty();
        if (uncertainty == null) {
            throw new InvalidMlResponseException("Missing uncertainty object in ML response");
        }
        if (uncertainty.method() == null || uncertainty.method().isBlank()) {
            throw new InvalidMlResponseException("Missing uncertainty.method in ML response");
        }
        Double score = uncertainty.score();
        if (score == null || !Double.isFinite(score) || score < 0.0 || score > 1.0) {
            throw new InvalidMlResponseException("Invalid uncertainty.score: " + score);
        }
        List<String> predictionSet = uncertainty.predictionSet();
        if (predictionSet == null) {
            throw new InvalidMlResponseException("Missing uncertainty.prediction_set in ML response");
        }
        if (predictionSet.size() > 2) {
            throw new InvalidMlResponseException("uncertainty.prediction_set exceeds max size 2: " + predictionSet);
        }
        Set<String> uniqueLabels = new HashSet<>();
        for (String label : predictionSet) {
            if (label == null || !VALID_LABELS.contains(label.toLowerCase())) {
                throw new InvalidMlResponseException("Invalid label in uncertainty.prediction_set: " + label);
            }
            if (!uniqueLabels.add(label.toLowerCase())) {
                throw new InvalidMlResponseException("Duplicate label in uncertainty.prediction_set: " + predictionSet);
            }
        }

        MlPredictResponse.ModelRef model = response.model();
        if (model == null || isBlank(model.name()) || isBlank(model.version()) || isBlank(model.stage())) {
            throw new InvalidMlResponseException("Missing required model metadata (name, version, stage)");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public static class InvalidMlResponseException extends RuntimeException {
        public InvalidMlResponseException(String message) {
            super(message);
        }
    }
}
