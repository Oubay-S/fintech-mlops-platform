package com.fintech.notification.service;

import com.fintech.notification.domain.EmailLog;
import com.fintech.notification.domain.EmailStatus;
import com.fintech.notification.domain.Notification;
import com.fintech.notification.domain.NotificationContact;
import com.fintech.notification.repository.EmailLogRepository;
import com.fintech.notification.repository.NotificationContactRepository;
import com.fintech.notification.repository.NotificationRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Isolated per-recipient transactional writer so concurrent duplicate deliveries
 * roll back only the duplicate insert cleanly without poisoning the caller session.
 */
@Service
public class NotificationTxHelper {

    public record CreatedNotification(UUID notificationId, UUID emailLogId, boolean shouldSendEmail) {
    }

    private final NotificationRepository notificationRepository;
    private final NotificationContactRepository contactRepository;
    private final EmailLogRepository emailLogRepository;
    private final NotificationMetrics metrics;
    private final boolean mailEnabled;

    public NotificationTxHelper(NotificationRepository notificationRepository,
                                NotificationContactRepository contactRepository,
                                EmailLogRepository emailLogRepository,
                                NotificationMetrics metrics,
                                @Value("${app.mail.enabled:true}") boolean mailEnabled) {
        this.notificationRepository = notificationRepository;
        this.contactRepository = contactRepository;
        this.emailLogRepository = emailLogRepository;
        this.metrics = metrics;
        this.mailEnabled = mailEnabled;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void upsertContact(UUID userId, String email, String displayName, String role) {
        NotificationContact contact = contactRepository.findById(userId)
                .orElseGet(() -> new NotificationContact(userId, email, displayName, role));
        contact.setEmail(email);
        contact.setDisplayName(displayName);
        contact.setRole(role);
        contact.setUpdatedAt(Instant.now());
        contactRepository.save(contact);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<CreatedNotification> createNotificationWithEmailLog(UUID eventId,
                                                                        NotificationEventMapper.NotificationDraft draft) {
        if (notificationRepository.existsByEventIdAndUserId(eventId, draft.userId())) {
            return Optional.empty();
        }

        Notification notification = new Notification(
                UUID.randomUUID(),
                draft.userId(),
                draft.type(),
                draft.title(),
                draft.body(),
                draft.payloadJson(),
                eventId
        );
        notification = notificationRepository.saveAndFlush(notification);
        metrics.record("in_app", "sent");

        Optional<NotificationContact> contactOpt = contactRepository.findById(draft.userId());
        if (!mailEnabled) {
            String recipient = contactOpt.map(NotificationContact::getEmail)
                    .filter(e -> !e.isBlank())
                    .orElse("unknown");
            EmailLog skipped = new EmailLog(
                    UUID.randomUUID(),
                    notification.getId(),
                    recipient,
                    EmailStatus.SKIPPED,
                    "Mail dispatch disabled (app.mail.enabled=false)"
            );
            emailLogRepository.saveAndFlush(skipped);
            metrics.record("email", "skipped");
            return Optional.of(new CreatedNotification(notification.getId(), skipped.getId(), false));
        }

        if (contactOpt.isEmpty() || contactOpt.get().getEmail() == null || contactOpt.get().getEmail().isBlank()) {
            // Keep retryable so out-of-order auth.user.registered events can resolve the recipient on retry
            EmailLog awaitingContact = new EmailLog(
                    UUID.randomUUID(),
                    notification.getId(),
                    "",
                    EmailStatus.PENDING,
                    "Awaiting contact email registration for user " + draft.userId()
            );
            awaitingContact.setNextAttemptAt(Instant.now().plusSeconds(30));
            emailLogRepository.saveAndFlush(awaitingContact);
            return Optional.of(new CreatedNotification(notification.getId(), awaitingContact.getId(), false));
        }

        EmailLog pending = new EmailLog(
                UUID.randomUUID(),
                notification.getId(),
                contactOpt.get().getEmail(),
                EmailStatus.PENDING,
                null
        );
        // Brief grace window prevents EmailRetryJob from racing the immediate initial send attempt
        pending.setNextAttemptAt(Instant.now().plusSeconds(30));
        emailLogRepository.saveAndFlush(pending);
        return Optional.of(new CreatedNotification(notification.getId(), pending.getId(), true));
    }
}
