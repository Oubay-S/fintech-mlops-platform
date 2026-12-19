package com.fintech.risk.job;

import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.outbox.EventEnvelope;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.risk.domain.ReviewCase;
import com.fintech.risk.domain.ReviewCaseStatus;
import com.fintech.risk.domain.ReviewOutcomeOutbox;
import com.fintech.risk.domain.ReviewResolution;
import com.fintech.risk.dto.RiskEvents;
import com.fintech.risk.metrics.RiskMetrics;
import com.fintech.risk.repository.ReviewCaseRepository;
import com.fintech.risk.repository.ReviewOutcomeOutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Multi-replica safe job (via {@code FOR UPDATE SKIP LOCKED}) that expires review cases
 * past their 24h deadline, writes {@code REJECT_EXPIRED} to {@code review_outcome_outbox},
 * and emits {@code risk.case.expired} to {@code risk.outbox} in one atomic DB transaction.
 */
@Component
public class ReviewCaseExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(ReviewCaseExpiryJob.class);
    private static final int BATCH_SIZE = 100;

    private final ReviewCaseRepository reviewCaseRepository;
    private final ReviewOutcomeOutboxRepository reviewOutcomeOutboxRepository;
    private final OutboxService outboxService;
    private final RiskMetrics riskMetrics;

    public ReviewCaseExpiryJob(ReviewCaseRepository reviewCaseRepository,
                               ReviewOutcomeOutboxRepository reviewOutcomeOutboxRepository,
                               OutboxService outboxService) {
        this(reviewCaseRepository, reviewOutcomeOutboxRepository, outboxService, (RiskMetrics) null);
    }

    @Autowired
    public ReviewCaseExpiryJob(ReviewCaseRepository reviewCaseRepository,
                               ReviewOutcomeOutboxRepository reviewOutcomeOutboxRepository,
                               OutboxService outboxService,
                               ObjectProvider<RiskMetrics> riskMetricsProvider) {
        this(reviewCaseRepository, reviewOutcomeOutboxRepository, outboxService,
                riskMetricsProvider != null ? riskMetricsProvider.getIfAvailable() : null);
    }

    public ReviewCaseExpiryJob(ReviewCaseRepository reviewCaseRepository,
                               ReviewOutcomeOutboxRepository reviewOutcomeOutboxRepository,
                               OutboxService outboxService,
                               RiskMetrics riskMetrics) {
        this.reviewCaseRepository = reviewCaseRepository;
        this.reviewOutcomeOutboxRepository = reviewOutcomeOutboxRepository;
        this.outboxService = outboxService;
        this.riskMetrics = riskMetrics;
    }

    @Scheduled(fixedDelayString = "${app.risk.review.expiry-check-ms:60000}")
    @Transactional
    public void expireOverdueCases() {
        Instant now = Instant.now();
        List<ReviewCase> expiredCases = reviewCaseRepository.findExpiredCasesForUpdate(now, PageRequest.of(0, BATCH_SIZE));
        if (expiredCases.isEmpty()) {
            return;
        }

        log.info("Expiring {} overdue review case(s)", expiredCases.size());

        for (ReviewCase rc : expiredCases) {
            if (rc.getStatus() != ReviewCaseStatus.OPEN && rc.getStatus() != ReviewCaseStatus.CLAIMED) {
                continue;
            }
            rc.setStatus(ReviewCaseStatus.EXPIRED);
            rc.setResolution(ReviewResolution.REJECT_EXPIRED);
            rc.setResolutionReason("Review deadline expired automatically");
            rc.setResolvedAt(now);
            rc.setClaimedBy(null);
            rc.setClaimedAt(null);
            reviewCaseRepository.save(rc);

            reviewOutcomeOutboxRepository.save(new ReviewOutcomeOutbox(
                    UUID.randomUUID(),
                    rc.getTransferId(),
                    rc.getId(),
                    ReviewResolution.REJECT_EXPIRED,
                    CorrelationContext.getCorrelationId()
            ));

            outboxService.enqueue(new EventEnvelope<>(
                    UUID.randomUUID(),
                    "risk.case.expired",
                    now,
                    CorrelationContext.getCorrelationId(),
                    new EventEnvelope.Actor("risk-service", "SERVICE"),
                    new EventEnvelope.Resource("REVIEW_CASE", rc.getId()),
                    new RiskEvents.CaseExpiredEvent(
                            rc.getId(), rc.getTransferId(), rc.getSenderId(), rc.getReceiverId(), now
                    )
            ));

            if (riskMetrics != null) {
                riskMetrics.recordReviewDecision(ReviewResolution.REJECT_EXPIRED);
            }
        }
    }
}
