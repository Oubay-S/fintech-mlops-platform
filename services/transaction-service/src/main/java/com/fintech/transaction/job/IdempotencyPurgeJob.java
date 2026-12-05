package com.fintech.transaction.job;

import com.fintech.transaction.repository.IdempotencyRecordRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Component
public class IdempotencyPurgeJob {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyPurgeJob.class);

    private final IdempotencyRecordRepository idempotencyRecordRepository;

    public IdempotencyPurgeJob(IdempotencyRecordRepository idempotencyRecordRepository) {
        this.idempotencyRecordRepository = idempotencyRecordRepository;
    }

    /**
     * Purges idempotency keys older than 24 hours. Runs once every hour.
     */
    @Scheduled(fixedDelay = 3600000)
    @Transactional
    public void purgeExpiredIdempotencyKeys() {
        Instant threshold = Instant.now().minus(24, ChronoUnit.HOURS);
        int deleted = idempotencyRecordRepository.deleteExpiredKeys(threshold);
        if (deleted > 0) {
            log.info("Purged {} expired idempotency keys older than 24 hours", deleted);
        }
    }
}
