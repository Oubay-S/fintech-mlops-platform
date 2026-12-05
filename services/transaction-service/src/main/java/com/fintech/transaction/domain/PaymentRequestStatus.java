package com.fintech.transaction.domain;

public enum PaymentRequestStatus {
    PENDING,
    DECLINED,
    CANCELLED,
    EXPIRED,
    PROCESSING,
    COMPLETED,
    REJECTED
}
