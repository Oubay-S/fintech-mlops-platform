package com.fintech.transaction.metrics;

import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.domain.TransferStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Emits the binding Prometheus/Micrometer business metrics contract defined in
 * {@code docs/conventions.md} §6 for {@code transaction-service}.
 *
 * <p>Common tags ({@code service}, {@code instance}) are attached globally by
 * {@code platform-starter}'s {@code ObservabilityConfig}.
 */
@Component
public class TransactionMetrics {

    private final MeterRegistry meterRegistry;

    public TransactionMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
        Counter.builder("fintech_risk_backpressure_total")
                .description("Total number of transfer decisions rejected by risk-service 503 backpressure (hold released)")
                .register(meterRegistry);
    }

    /**
     * Records a transfer status transition.
     *
     * @param status transfer status ({@code PROCESSING}, {@code COMPLETED}, {@code REJECTED}, {@code PENDING_REVIEW})
     * @param reason decision/rejection reason code, or {@code "none"} when absent
     */
    public void recordTransferTransition(TransferStatus status, String reason) {
        String safeReason = (reason == null || reason.isBlank()) ? "none" : reason;
        Counter.builder("fintech_transfers_total")
                .description("Total number of transfer lifecycle status transitions")
                .tag("status", status.name())
                .tag("reason", safeReason)
                .register(meterRegistry)
                .increment();
    }

    /**
     * Records a payment request status transition using the exact {@link PaymentRequestStatus} enum name.
     */
    public void recordPaymentRequestTransition(PaymentRequestStatus status) {
        Counter.builder("fintech_payment_requests_total")
                .description("Total number of payment request lifecycle status transitions")
                .tag("status", status.name())
                .register(meterRegistry)
                .increment();
    }

    /**
     * Records wall-clock wait duration for ascending-order {@code SELECT ... FOR UPDATE} wallet locking.
     *
     * @param duration elapsed lock acquisition duration
     * @param outcome  {@code "acquired"} or {@code "timeout"}
     */
    public void recordWalletLockWait(Duration duration, String outcome) {
        Timer.builder("fintech_wallet_lock_wait_seconds")
                .description("Time spent acquiring pessimistic write locks on wallets")
                .tag("outcome", outcome)
                .register(meterRegistry)
                .record(duration);
    }

    /**
     * Records an explicit M2M authentication/authorization rejection (401/403) when calling risk-service.
     */
    public void recordRiskAuthFailure(String httpStatus) {
        Counter.builder("fintech_risk_auth_failures_total")
                .description("Total number of 401/403 auth failures calling risk-service")
                .tag("status", httpStatus)
                .register(meterRegistry)
                .increment();
    }

    /**
     * Records a 503 review-queue backpressure refusal from risk-service (Tx1 hold released as REJECTED/SYSTEM_ERROR).
     */
    public void recordRiskBackpressure() {
        Counter.builder("fintech_risk_backpressure_total")
                .description("Total number of transfer decisions rejected by risk-service 503 backpressure (hold released)")
                .register(meterRegistry)
                .increment();
    }
}
