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
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Best-effort SMTP email dispatcher (Mailpit in local/compose environments).
 * Failures never bubble up to callers; rows stay FAILED with exponential backoff for EmailRetryJob.
 */
@Service
public class EmailDispatchService {

    private static final Logger log = LoggerFactory.getLogger(EmailDispatchService.class);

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

    @Transactional
    public void attemptSendById(UUID emailLogId) {
        emailLogRepository.findByIdForUpdate(emailLogId).ifPresent(this::attemptSend);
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

        // Resolve deferred recipient if the event arrived before auth.user.registered contact sync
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
                    long backoffSeconds = Math.min(30L * (1L << Math.min(emailLog.getAttempts() - 1, 4)), 300L);
                    emailLog.setStatus(EmailStatus.PENDING);
                    emailLog.setFailureReason("Awaiting contact email registration for user " + notification.getUserId());
                    emailLog.setNextAttemptAt(Instant.now().plusSeconds(backoffSeconds));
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
            log.debug("Sent notification email [{}] to {}", emailLog.getId(), emailLog.getRecipient());
        } catch (Exception ex) {
            long backoffSeconds = Math.min(30L * (1L << Math.min(emailLog.getAttempts() - 1, 4)), 300L);
            emailLog.setStatus(EmailStatus.FAILED);
            emailLog.setFailureReason(truncate(ex.getMessage(), 1000));
            emailLog.setNextAttemptAt(Instant.now().plusSeconds(backoffSeconds));
            emailLogRepository.save(emailLog);
            metrics.record("email", "failed");
            log.warn("Failed to send notification email [{}] (attempt {}), next retry in {}s: {}",
                    emailLog.getId(), emailLog.getAttempts(), backoffSeconds, ex.getMessage());
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "Unknown SMTP error";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
