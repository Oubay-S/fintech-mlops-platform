package com.fintech.notification.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Micrometer metrics for notification-service (docs/conventions.md Section 6):
 * - fintech_notifications_sent_total{channel, outcome}
 */
@Component
public class NotificationMetrics {

    public static final String NOTIFICATIONS_SENT_TOTAL = "fintech_notifications_sent_total";

    private final MeterRegistry meterRegistry;
    private final ConcurrentMap<String, Counter> counters = new ConcurrentHashMap<>();

    public NotificationMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void record(String channel, String outcome) {
        String key = channel + ":" + outcome;
        counters.computeIfAbsent(key, k -> Counter.builder(NOTIFICATIONS_SENT_TOTAL)
                        .description("Total notifications processed by channel and outcome")
                        .tag("channel", channel)
                        .tag("outcome", outcome)
                        .register(meterRegistry))
                .increment();
    }
}
