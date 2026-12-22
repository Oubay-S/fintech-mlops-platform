package com.fintech.notification.service;

import com.fintech.notification.domain.EmailLog;
import com.fintech.notification.domain.EmailStatus;
import com.fintech.notification.domain.Notification;
import com.fintech.notification.domain.NotificationContact;
import com.fintech.notification.repository.EmailLogRepository;
import com.fintech.notification.repository.NotificationContactRepository;
import com.fintech.notification.repository.NotificationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Best-effort SMTP email dispatcher (Mailpit in local/compose environments).
 * Claiming and result persistence use short DB transactions; network SMTP calls run outside transactions.
 */
@Service
public class EmailDispatchService {

    private static final Logger log = LoggerFactory.getLogger(EmailDispatchService.class);
    private static final List<EmailStatus> RETRYABLE = List.of(EmailStatus.PENDING, EmailStatus.FAILED);
    private static final long LEASE_SECONDS = 60L;

    public record ClaimedEmail(UUID emailLogId, String recipient, String subject, String body, int attemptNumber) {
    }

    private final EmailLogRepository emailLogRepository;
    private final NotificationRepository notificationRepository;
    private final NotificationContactRepository contactRepository;
    private final ObjectProvider<JavaMailSender> mailSenderProvider;
    private final NotificationMetrics metrics;
    private final String fromAddress;
    private final boolean mailEnabled;
    private final int maxAttempts;

    public EmailDispatchService(EmailLogRepository emailLogRepository,
                                NotificationRepository notificationRepository,
                                ObjectProvider<JavaMailSender> mailSenderProvider,
                                NotificationMetrics metrics,
                                String fromAddress,
                                boolean mailEnabled) {
        this(emailLogRepository, notificationRepository, null, mailSenderProvider, metrics, fromAddress, mailEnabled, 5);
    }

    @Autowired
    public EmailDispatchService(EmailLogRepository emailLogRepository,
                                NotificationRepository notificationRepository,
                                NotificationContactRepository contactRepository,
                                ObjectProvider<JavaMailSender> mailSenderProvider,
                                NotificationMetrics metrics,
                                @Value("${app.mail.from:no-reply@fintech.local}") String fromAddress,
                                @Value("${app.mail.enabled:true}") boolean mailEnabled,
                                @Value("${app.notification.email-max-attempts:5}") int maxAttempts) {
        this.emailLogRepository = emailLogRepository;
        this.notificationRepository = notificationRepository;
        this.contactRepository = contactRepository;
        this.mailSenderProvider = mailSenderProvider;
        this.metrics = metrics;
        this.fromAddress = fromAddress;
        this.mailEnabled = mailEnabled;
        this.maxAttempts = maxAttempts;
    }

    /**
     * Claims a batch of due emails inside a short transaction using SKIP LOCKED and a temporary lease
     * so DB connections and row locks are released before any SMTP network I/O occurs.
     */
    @Transactional
    public List<ClaimedEmail> claimDueEmails(int batchSize) {
        Instant now = Instant.now();
        List<EmailLog> due = emailLogRepository.findDueForRetry(
                RETRYABLE,
                maxAttempts,
                now,
                PageRequest.of(0, batchSize)
        );
        if (due.isEmpty()) {
            return List.of();
        }

        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        List<ClaimedEmail> claimed = new ArrayList<>();

        for (EmailLog emailLog : due) {
            if (!mailEnabled || mailSender == null) {
                emailLog.setStatus(EmailStatus.SKIPPED);
                emailLog.setFailureReason(mailSender == null ? "JavaMailSender not configured" : "Mail dispatch disabled");
                emailLogRepository.save(emailLog);
                metrics.record("email", "skipped");
                continue;
            }

            Notification notification = notificationRepository.findById(emailLog.getNotificationId()).orElse(null);
            if (notification == null) {
                emailLog.setStatus(EmailStatus.SKIPPED);
                emailLog.setFailureReason("Referenced notification not found");
                emailLogRepository.save(emailLog);
                metrics.record("email", "skipped");
                continue;
            }

            if (emailLog.getRecipient() == null || emailLog.getRecipient().isBlank()) {
                Optional<NotificationContact> contactOpt = contactRepository != null
                        ? contactRepository.findById(notification.getUserId())
                        : Optional.empty();
                if (contactOpt.isPresent() && contactOpt.get().getEmail() != null && !contactOpt.get().getEmail().isBlank()) {
                    emailLog.setRecipient(contactOpt.get().getEmail());
                } else {
                    int nextAttempts = emailLog.getAttempts() + 1;
                    emailLog.setAttempts(nextAttempts);
                    if (nextAttempts >= maxAttempts) {
                        emailLog.setStatus(EmailStatus.SKIPPED);
                        emailLog.setFailureReason("No contact email registered after " + nextAttempts + " attempts");
                        metrics.record("email", "skipped");
                    } else {
                        long backoffSeconds = backoffSeconds(nextAttempts);
                        emailLog.setStatus(EmailStatus.PENDING);
                        emailLog.setFailureReason("Awaiting contact email registration for user " + notification.getUserId());
                        emailLog.setNextAttemptAt(now.plusSeconds(backoffSeconds));
                    }
                    emailLogRepository.save(emailLog);
                    continue;
                }
            }

            int attempt = emailLog.getAttempts() + 1;
            emailLog.setAttempts(attempt);
            emailLog.setNextAttemptAt(now.plusSeconds(LEASE_SECONDS));
            emailLogRepository.save(emailLog);
            claimed.add(new ClaimedEmail(
                    emailLog.getId(),
                    emailLog.getRecipient(),
                    notification.getTitle(),
                    notification.getBody(),
                    attempt
            ));
        }
        return claimed;
    }

    /**
     * Executes SMTP delivery outside any DB transaction and persists the result in a short transaction.
     */
    public void sendClaimed(ClaimedEmail claimed) {
        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        if (!mailEnabled || mailSender == null) {
            recordSkipped(claimed.emailLogId(), mailSender == null ? "JavaMailSender not configured" : "Mail dispatch disabled");
            return;
        }
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(fromAddress);
            message.setTo(claimed.recipient());
            message.setSubject(claimed.subject());
            message.setText(claimed.body());
            mailSender.send(message);
            recordSent(claimed.emailLogId());
            log.debug("Sent notification email [{}] to {}", claimed.emailLogId(), claimed.recipient());
        } catch (Exception ex) {
            long backoff = backoffSeconds(claimed.attemptNumber());
            recordFailed(claimed.emailLogId(), truncate(ex.getMessage(), 1000), backoff);
            log.warn("Failed to send notification email [{}] (attempt {}), next retry in {}s: {}",
                    claimed.emailLogId(), claimed.attemptNumber(), backoff, ex.getMessage());
        }
    }

    @Transactional
    public void recordSent(UUID emailLogId) {
        emailLogRepository.findById(emailLogId).ifPresent(emailLog -> {
            emailLog.setStatus(EmailStatus.SENT);
            emailLog.setSentAt(Instant.now());
            emailLog.setFailureReason(null);
            emailLogRepository.save(emailLog);
            metrics.record("email", "sent");
        });
    }

    @Transactional
    public void recordFailed(UUID emailLogId, String reason, long backoffSeconds) {
        emailLogRepository.findById(emailLogId).ifPresent(emailLog -> {
            emailLog.setStatus(EmailStatus.FAILED);
            emailLog.setFailureReason(reason);
            emailLog.setNextAttemptAt(Instant.now().plusSeconds(backoffSeconds));
            emailLogRepository.save(emailLog);
            metrics.record("email", "failed");
        });
    }

    @Transactional
    public void recordSkipped(UUID emailLogId, String reason) {
        emailLogRepository.findById(emailLogId).ifPresent(emailLog -> {
            emailLog.setStatus(EmailStatus.SKIPPED);
            emailLog.setFailureReason(reason);
            emailLogRepository.save(emailLog);
            metrics.record("email", "skipped");
        });
    }

    @Transactional
    public void attemptSend(EmailLog emailLog) {
        if (emailLog.getStatus() == EmailStatus.SENT || emailLog.getStatus() == EmailStatus.SKIPPED) {
            return;
        }
        if (emailLog.getStatus() == EmailStatus.FAILED
                && emailLog.getNextAttemptAt() != null
                && emailLog.getNextAttemptAt().isAfter(Instant.now())) {
            return;
        }
        JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
        if (!mailEnabled || mailSender == null) {
            emailLog.setStatus(EmailStatus.SKIPPED);
            emailLog.setFailureReason(mailSender == null ? "JavaMailSender not configured" : "Mail dispatch disabled");
            emailLogRepository.save(emailLog);
            metrics.record("email", "skipped");
            return;
        }

        Notification notification = notificationRepository.findById(emailLog.getNotificationId()).orElse(null);
        if (notification == null) {
            emailLog.setStatus(EmailStatus.SKIPPED);
            emailLog.setFailureReason("Referenced notification not found");
            emailLogRepository.save(emailLog);
            metrics.record("email", "skipped");
            return;
        }

        if (emailLog.getRecipient() == null || emailLog.getRecipient().isBlank()) {
            Optional<NotificationContact> contactOpt = contactRepository != null
                    ? contactRepository.findById(notification.getUserId())
                    : Optional.empty();
            if (contactOpt.isPresent() && contactOpt.get().getEmail() != null && !contactOpt.get().getEmail().isBlank()) {
                emailLog.setRecipient(contactOpt.get().getEmail());
            } else {
                emailLog.setAttempts(emailLog.getAttempts() + 1);
                if (emailLog.getAttempts() >= maxAttempts) {
                    emailLog.setStatus(EmailStatus.SKIPPED);
                    emailLog.setFailureReason("No contact email registered after " + emailLog.getAttempts() + " attempts");
                    emailLogRepository.save(emailLog);
                    metrics.record("email", "skipped");
                } else {
                    emailLog.setStatus(EmailStatus.PENDING);
                    emailLog.setFailureReason("Awaiting contact email registration for user " + notification.getUserId());
                    emailLog.setNextAttemptAt(Instant.now().plusSeconds(backoffSeconds(emailLog.getAttempts())));
                    emailLogRepository.save(emailLog);
                }
                return;
            }
        }

        emailLog.setAttempts(emailLog.getAttempts() + 1);
        try {
            SimpleMailMessage message = new SimpleMailMessage();
            message.setFrom(fromAddress);
            message.setTo(emailLog.getRecipient());
            message.setSubject(notification.getTitle());
            message.setText(notification.getBody());
            mailSender.send(message);

            emailLog.setStatus(EmailStatus.SENT);
            emailLog.setSentAt(Instant.now());
            emailLog.setFailureReason(null);
            emailLogRepository.save(emailLog);
            metrics.record("email", "sent");
        } catch (Exception ex) {
            long backoff = backoffSeconds(emailLog.getAttempts());
            emailLog.setStatus(EmailStatus.FAILED);
            emailLog.setFailureReason(truncate(ex.getMessage(), 1000));
            emailLog.setNextAttemptAt(Instant.now().plusSeconds(backoff));
            emailLogRepository.save(emailLog);
            metrics.record("email", "failed");
        }
    }

    private static long backoffSeconds(int attempts) {
        return Math.min(30L * (1L << Math.min(Math.max(attempts - 1, 0), 4)), 300L);
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "Unknown SMTP error";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
