package com.fintech.audit.dto;

import java.util.UUID;

public record ChainVerificationResponse(
        boolean valid,
        long checkedEvents,
        UUID brokenEventId,
        String reason
) {
}
