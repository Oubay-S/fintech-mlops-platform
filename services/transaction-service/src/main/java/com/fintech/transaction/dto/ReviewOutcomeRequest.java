package com.fintech.transaction.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

import java.util.UUID;

public record ReviewOutcomeRequest(
        @NotBlank(message = "outcome is mandatory (APPROVE, REJECT, REJECT_EXPIRED)")
        @Pattern(regexp = "^(?i)(APPROVE|REJECT|REJECT_EXPIRED)$", message = "outcome must be APPROVE, REJECT, or REJECT_EXPIRED")
        String outcome,

        UUID caseId
) {
}
