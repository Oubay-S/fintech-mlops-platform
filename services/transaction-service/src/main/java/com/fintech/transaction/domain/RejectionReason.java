package com.fintech.transaction.domain;

public enum RejectionReason {
    RISK_POLICY,
    ANALYST_DECISION,
    REVIEW_EXPIRED,
    INSUFFICIENT_FUNDS,
    ACCOUNT_RESTRICTED,
    SYSTEM_ERROR
}
