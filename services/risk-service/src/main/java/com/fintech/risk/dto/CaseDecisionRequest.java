package com.fintech.risk.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record CaseDecisionRequest(
        @NotBlank(message = "decision is required (APPROVE or REJECT)")
        @Pattern(regexp = "^(?i)(APPROVE|REJECT)$", message = "decision must be APPROVE or REJECT")
        String decision,

        @NotBlank(message = "reason is required")
        @Size(min = 10, max = 2000, message = "reason must be at least 10 characters")
        String reason
) {
}
