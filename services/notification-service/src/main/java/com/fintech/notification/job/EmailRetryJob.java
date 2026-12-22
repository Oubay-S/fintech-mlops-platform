package com.fintech.notification.job;

import com.fintech.notification.service.EmailDispatchService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Claims pending/failed outbound emails in a short transaction (SKIP LOCKED + lease),
 * then dispatches SMTP outside any DB transaction so slow/down Mailpit never exhausts HikariCP.
 */
@Component
public class EmailRetryJob {

    private static final Logger log = LoggerFactory.getLogger(EmailRetryJob.class);

    private final EmailDispatchService emailDispatchService;
    private final int batchSize;

    public EmailRetryJob(EmailDispatchService emailDispatchService,
                         @Value("${app.notification.email-batch-size:50}") int batchSize) {
        this.emailDispatchService = emailDispatchService;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${app.notification.email-retry-ms:5000}")
    public int retryDueEmails() {
        List<EmailDispatchService.ClaimedEmail> claimed = emailDispatchService.claimDueEmails(batchSize);
        if (claimed.isEmpty()) {
            return 0;
        }
        log.debug("Dispatching {} claimed notification email(s)", claimed.size());
        for (EmailDispatchService.ClaimedEmail email : claimed) {
            emailDispatchService.sendClaimed(email);
        }
        return claimed.size();
    }
}
