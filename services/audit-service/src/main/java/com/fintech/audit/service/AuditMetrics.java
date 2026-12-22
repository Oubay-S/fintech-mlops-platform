package com.fintech.audit.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Micrometer metrics for audit-service (docs/conventions.md Section 6):
 * - fintech_audit_events_total{action}
 */
@Component
public class AuditMetrics {

    public static final String AUDIT_EVENTS_TOTAL = "fintech_audit_events_total";

    private final MeterRegistry meterRegistry;
    private final ConcurrentMap<String, Counter> counters = new ConcurrentHashMap<>();

    public AuditMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void record(String action) {
        String safeAction = (action == null || action.isBlank()) ? "UNKNOWN" : action;
        counters.computeIfAbsent(safeAction, a -> Counter.builder(AUDIT_EVENTS_TOTAL)
                        .description("Total immutable audit events appended by action")
                        .tag("action", a)
                        .register(meterRegistry))
                .increment();
    }
}
