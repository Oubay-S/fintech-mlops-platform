package com.fintech.risk.metrics;

import com.fintech.risk.domain.DecisionReasonCode;
import com.fintech.risk.domain.ReviewResolution;
import com.fintech.risk.domain.RiskDecisionType;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Emits the binding Prometheus/Micrometer business metrics contract defined in
 * {@code docs/conventions.md} §6 for {@code risk-service}.
 *
 * <p>Common tags ({@code service}, {@code instance}) are attached globally by
 * {@code platform-starter}'s {@code ObservabilityConfig}.
 */
@Component
public class RiskMetrics {

    private final MeterRegistry meterRegistry;
    private final AtomicLong openHighPriority = new AtomicLong(0);
    private final AtomicLong openMediumPriority = new AtomicLong(0);
    private final AtomicLong openLowPriority = new AtomicLong(0);
    private final AtomicLong oldestOpenCaseAgeSeconds = new AtomicLong(0);

    public RiskMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;

        Gauge.builder("fintech_review_cases_open", openHighPriority, AtomicLong::get)
                .description("Number of open or claimed review cases by priority bucket")
                .tag("priority", "HIGH")
                .register(meterRegistry);
        Gauge.builder("fintech_review_cases_open", openMediumPriority, AtomicLong::get)
                .description("Number of open or claimed review cases by priority bucket")
                .tag("priority", "MEDIUM")
                .register(meterRegistry);
        Gauge.builder("fintech_review_cases_open", openLowPriority, AtomicLong::get)
                .description("Number of open or claimed review cases by priority bucket")
                .tag("priority", "LOW")
                .register(meterRegistry);

        Gauge.builder("fintech_review_case_oldest_age_seconds", oldestOpenCaseAgeSeconds, AtomicLong::get)
                .description("Age in seconds of the oldest open or claimed review case")
                .register(meterRegistry);

        Counter.builder("fintech_review_backpressure_rejections_total")
                .description("Total number of new PENDING_REVIEW decisions rejected with HTTP 503 due to max-open cap")
                .register(meterRegistry);
    }

    /**
     * Records a risk decision outcome with the exact PromQL contract tags used by alerting rules:
     * {@code decision}, {@code reason} ({@code "none"} when absent), {@code degraded}, {@code scored}.
     */
    public void recordDecision(RiskDecisionType decision, DecisionReasonCode reason, boolean degraded, boolean scored) {
        String reasonTag = reason != null ? reason.name() : "none";
        Counter.builder("fintech_decisions_total")
                .description("Total number of risk decisions evaluated by policy")
                .tag("decision", decision.name())
                .tag("reason", reasonTag)
                .tag("degraded", String.valueOf(degraded))
                .tag("scored", String.valueOf(scored))
                .register(meterRegistry)
                .increment();
    }

    /**
     * Records latency and outcome of a call to FastAPI ML Serving.
     *
     * @param duration elapsed duration
     * @param outcome  finite label: {@code success}, {@code invalid_response}, {@code timeout},
     *                 {@code error}, {@code circuit_open}, {@code bulkhead_full}, {@code auth_error}
     */
    public void recordMlCall(Duration duration, String outcome) {
        Timer.builder("fintech_ml_call_seconds")
                .description("Latency and outcome of calls to ML Serving POST /predict")
                .tag("outcome", outcome)
                .register(meterRegistry)
                .record(duration);
    }

    /**
     * Records an analyst or automatic expiry review case resolution.
     */
    public void recordReviewDecision(ReviewResolution resolution) {
        Counter.builder("fintech_review_decisions_total")
                .description("Total number of resolved review cases by resolution type")
                .tag("resolution", resolution.name())
                .register(meterRegistry)
                .increment();
    }

    /**
     * Records a new PENDING_REVIEW decision rejected with HTTP 503 due to review queue backpressure.
     */
    public void recordBackpressureRejection() {
        Counter.builder("fintech_review_backpressure_rejections_total")
                .description("Total number of new PENDING_REVIEW decisions rejected with HTTP 503 due to max-open cap")
                .register(meterRegistry)
                .increment();
    }

    /**
     * Updates cached review queue gauges (O(1) on Prometheus scrapes).
     */
    public void updateOpenQueueGauges(long highCount, long mediumCount, long lowCount, long oldestAgeSeconds) {
        openHighPriority.set(Math.max(0, highCount));
        openMediumPriority.set(Math.max(0, mediumCount));
        openLowPriority.set(Math.max(0, lowCount));
        oldestOpenCaseAgeSeconds.set(Math.max(0, oldestAgeSeconds));
    }

    public long getOpenCasesSnapshot() {
        return openHighPriority.get() + openMediumPriority.get() + openLowPriority.get();
    }
}
