package com.fintech.risk.job;

import com.fintech.risk.service.ReviewCaseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Periodically refreshes cached open review queue gauges so Prometheus scrapes remain O(1).
 */
@Component
public class RiskMetricsRefresher {

    private static final Logger log = LoggerFactory.getLogger(RiskMetricsRefresher.class);

    private final ReviewCaseService reviewCaseService;

    public RiskMetricsRefresher(ReviewCaseService reviewCaseService) {
        this.reviewCaseService = reviewCaseService;
    }

    @Scheduled(fixedDelayString = "${app.risk.review.metrics-refresh-ms:15000}", initialDelay = 5000)
    public void refresh() {
        try {
            reviewCaseService.refreshOpenQueueMetrics();
        } catch (Exception ex) {
            log.debug("Failed to refresh open review queue metrics: {}", ex.getMessage());
        }
    }
}
