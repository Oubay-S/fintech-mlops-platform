package com.fintech.risk.dto;

import jakarta.validation.constraints.AssertTrue;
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
    @AssertTrue(message = "reason must contain at least 10 non-whitespace characters")
    public boolean isReasonTrimmedLengthValid() {
        if (reason == null) {
            return true; // handled by @NotBlank
        }
        int trimmedLen = reason.trim().length();
        return trimmedLen >= 10 && trimmedLen <= 2000;
    }
}
