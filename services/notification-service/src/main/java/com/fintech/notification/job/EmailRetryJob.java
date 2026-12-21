package com.fintech.notification.job;

import com.fintech.notification.domain.EmailLog;
import com.fintech.notification.domain.EmailStatus;
import com.fintech.notification.repository.EmailLogRepository;
import com.fintech.notification.service.EmailDispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

/**
 * Retries pending/failed outbound emails using SKIP LOCKED for multi-replica safety.
 */
@Component
public class EmailRetryJob {

    private static final Logger log = LoggerFactory.getLogger(EmailRetryJob.class);
    private static final List<EmailStatus> RETRYABLE = List.of(EmailStatus.PENDING, EmailStatus.FAILED);

    private final EmailLogRepository emailLogRepository;
    private final EmailDispatchService emailDispatchService;
    private final int maxAttempts;
    private final int batchSize;

    public EmailRetryJob(EmailLogRepository emailLogRepository,
                         EmailDispatchService emailDispatchService,
                         @Value("${app.notification.email-max-attempts:5}") int maxAttempts,
                         @Value("${app.notification.email-batch-size:50}") int batchSize) {
        this.emailLogRepository = emailLogRepository;
        this.emailDispatchService = emailDispatchService;
        this.maxAttempts = maxAttempts;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${app.notification.email-retry-ms:30000}")
    @Transactional
    public int retryDueEmails() {
        List<EmailLog> due = emailLogRepository.findDueForRetry(
                RETRYABLE,
                maxAttempts,
                Instant.now(),
                PageRequest.of(0, batchSize)
        );
        if (due.isEmpty()) {
            return 0;
        }
        log.debug("Retrying {} due notification email(s)", due.size());
        for (EmailLog emailLog : due) {
            emailDispatchService.attemptSend(emailLog);
        }
        return due.size();
    }
}
