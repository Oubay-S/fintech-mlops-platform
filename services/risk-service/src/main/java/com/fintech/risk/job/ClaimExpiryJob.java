package com.fintech.risk.job;

import com.fintech.risk.domain.ReviewCase;
import com.fintech.risk.domain.ReviewCaseStatus;
import com.fintech.risk.repository.ReviewCaseRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * Multi-replica safe job (via {@code FOR UPDATE SKIP LOCKED}) that reopens review cases
 * whose analyst soft-claim has exceeded {@code app.risk.review.claim-expiry-minutes} (default 15m).
 */
@Component
public class ClaimExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(ClaimExpiryJob.class);
    private static final int BATCH_SIZE = 100;

    private final ReviewCaseRepository reviewCaseRepository;

    @Value("${app.risk.review.claim-expiry-minutes:15}")
    private long claimExpiryMinutes = 15;

    public ClaimExpiryJob(ReviewCaseRepository reviewCaseRepository) {
        this.reviewCaseRepository = reviewCaseRepository;
    }

    @Scheduled(fixedDelayString = "${app.risk.review.claim-expiry-check-ms:60000}")
    @Transactional
    public void reopenExpiredClaims() {
        Instant threshold = Instant.now().minus(claimExpiryMinutes, ChronoUnit.MINUTES);
        List<ReviewCase> staleClaims = reviewCaseRepository.findExpiredClaimsForUpdate(threshold, PageRequest.of(0, BATCH_SIZE));
        if (staleClaims.isEmpty()) {
            return;
        }

        log.info("Reopening {} review case(s) with claims older than {} minutes", staleClaims.size(), claimExpiryMinutes);

        for (ReviewCase rc : staleClaims) {
            if (rc.getStatus() != ReviewCaseStatus.CLAIMED) {
                continue;
            }
            rc.setStatus(ReviewCaseStatus.OPEN);
            rc.setClaimedBy(null);
            rc.setClaimedAt(null);
            reviewCaseRepository.save(rc);
        }
    }
}
