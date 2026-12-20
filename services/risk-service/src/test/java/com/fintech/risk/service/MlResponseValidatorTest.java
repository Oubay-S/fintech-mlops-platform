package com.fintech.risk.service;

import com.fintech.risk.dto.MlPredictResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MlResponseValidatorTest {

    @Test
    @DisplayName("Accepts valid 1.x ML Serving response including empty and ambiguous sets")
    void testValidResponses() {
        UUID reqId = UUID.randomUUID();
        for (List<String> set : List.of(List.of("legit"), List.of("fraud"), List.of("legit", "fraud"), List.<String>of())) {
            MlPredictResponse resp = new MlPredictResponse(
                    "1.0", reqId, "ALLOW", 0.05,
                    new MlPredictResponse.UncertaintyEstimate("mondrian_conformal", 0.99, set, 0.12),
                    new MlPredictResponse.ModelRef("fraud-detector", "1", "Production", "production"),
                    null, 4.2
            );
            assertThatCode(() -> MlResponseValidator.validate(resp, reqId)).doesNotThrowAnyException();
        }
    }

    @Test
    @DisplayName("Rejects unsupported major schema_version, mismatched request_id, invalid prob, and bad sets")
    void testInvalidResponses() {
        UUID reqId = UUID.randomUUID();
        MlPredictResponse.ModelRef model = new MlPredictResponse.ModelRef("fraud-detector", "1", "Production", "production");
        MlPredictResponse.UncertaintyEstimate unc =
                new MlPredictResponse.UncertaintyEstimate("split_conformal", 0.95, List.of("legit"), 0.08);

        assertThatThrownBy(() -> MlResponseValidator.validate(null, reqId))
                .isInstanceOf(MlResponseValidator.InvalidMlResponseException.class);

        assertThatThrownBy(() -> MlResponseValidator.validate(
                new MlPredictResponse("2.0", reqId, "ALLOW", 0.1, unc, model, null, 1.0), reqId))
                .isInstanceOf(MlResponseValidator.InvalidMlResponseException.class)
                .hasMessageContaining("schema_version");

        assertThatThrownBy(() -> MlResponseValidator.validate(
                new MlPredictResponse("1.0", UUID.randomUUID(), "ALLOW", 0.1, unc, model, null, 1.0), reqId))
                .isInstanceOf(MlResponseValidator.InvalidMlResponseException.class)
                .hasMessageContaining("request_id");

        assertThatThrownBy(() -> MlResponseValidator.validate(
                new MlPredictResponse("1.0", reqId, "ALLOW", 1.2, unc, model, null, 1.0), reqId))
                .isInstanceOf(MlResponseValidator.InvalidMlResponseException.class)
                .hasMessageContaining("fraud_probability");

        assertThatThrownBy(() -> MlResponseValidator.validate(
                new MlPredictResponse("1.0", reqId, "ALLOW", Double.NaN, unc, model, null, 1.0), reqId))
                .isInstanceOf(MlResponseValidator.InvalidMlResponseException.class);

        assertThatThrownBy(() -> MlResponseValidator.validate(
                new MlPredictResponse("1.0", reqId, "ALLOW", 0.1,
                        new MlPredictResponse.UncertaintyEstimate("split_conformal", 0.95, List.of("legit", "legit"), 0.1),
                        model, null, 1.0), reqId))
                .isInstanceOf(MlResponseValidator.InvalidMlResponseException.class)
                .hasMessageContaining("Duplicate");

        assertThatThrownBy(() -> MlResponseValidator.validate(
                new MlPredictResponse("1.0", reqId, "ALLOW", 0.1,
                        new MlPredictResponse.UncertaintyEstimate("split_conformal", 0.95, List.of("unknown"), 0.1),
                        model, null, 1.0), reqId))
                .isInstanceOf(MlResponseValidator.InvalidMlResponseException.class)
                .hasMessageContaining("Invalid label");
    }
}
