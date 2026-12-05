package com.fintech.transaction.dto;

import jakarta.validation.constraints.NotBlank;

import java.util.UUID;

public record ReviewOutcomeRequest(
        @NotBlank(message = "outcome is mandatory (APPROVE, REJECT, REJECT_EXPIRED)")
        String outcome,

        UUID caseId
) {
}
