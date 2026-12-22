package com.fintech.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fintech.notification.domain.EmailLog;
import com.fintech.notification.domain.EmailStatus;
import com.fintech.notification.domain.Notification;
import com.fintech.notification.domain.NotificationContact;
import com.fintech.notification.repository.EmailLogRepository;
import com.fintech.notification.repository.NotificationContactRepository;
import com.fintech.notification.repository.NotificationRepository;
import com.fintech.notification.service.EmailDispatchService;
import com.fintech.notification.service.NotificationEventListener;
import com.fintech.notification.service.NotificationEventMapper;
import com.fintech.notification.service.NotificationMetrics;
import com.fintech.notification.service.NotificationService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NotificationServiceUnitTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private NotificationContactRepository contactRepository;
    private NotificationEventMapper mapper;

    @BeforeEach
    void setUp() {
        contactRepository = mock(NotificationContactRepository.class);
        mapper = new NotificationEventMapper(contactRepository, objectMapper);
    }

    @Test
    @DisplayName("TransferCompleted notifies both sender and receiver; TransferSentToReview hides risk internals")
    void testTransferFanOutAndPrivacy() {
        UUID senderId = UUID.randomUUID();
        UUID receiverId = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();

        ObjectNode completed = objectMapper.createObjectNode();
        completed.put("transferId", transferId.toString());
        completed.put("senderId", senderId.toString());
        completed.put("receiverId", receiverId.toString());
        completed.put("amount", "125.50");
        completed.put("type", "TRANSFER");

        List<NotificationEventMapper.NotificationDraft> completedDrafts =
                mapper.map("transaction.transfer.completed", completed);
        assertThat(completedDrafts).hasSize(2);
        assertThat(completedDrafts).extracting(NotificationEventMapper.NotificationDraft::userId)
                .containsExactlyInAnyOrder(senderId, receiverId);

        ObjectNode review = objectMapper.createObjectNode();
        review.put("transferId", transferId.toString());
        review.put("senderId", senderId.toString());
        review.put("receiverId", receiverId.toString());
        review.put("amount", "5000.00");
        review.put("decisionId", UUID.randomUUID().toString());
        review.put("degraded", true);

        List<NotificationEventMapper.NotificationDraft> reviewDrafts =
                mapper.map("transaction.transfer.review_queued", review);
        assertThat(reviewDrafts).hasSize(1);
        assertThat(reviewDrafts.get(0).userId()).isEqualTo(senderId);
        assertThat(reviewDrafts.get(0).payloadJson()).doesNotContain("decisionId").doesNotContain("degraded");
        assertThat(reviewDrafts.get(0).body()).doesNotContain("degraded").doesNotContain("model");
    }

    @Test
    @DisplayName("NewCaseOpened notifies registered analysts; PaymentRequestExpired notifies requester and payer")
    void testCaseOpenedAndPaymentRequestExpired() {
        UUID analystId = UUID.randomUUID();
        when(contactRepository.findByRoleIgnoreCase("ANALYST"))
                .thenReturn(List.of(new NotificationContact(analystId, "analyst@fintech.test", "Analyst", "ANALYST")));

        ObjectNode caseOpened = objectMapper.createObjectNode();
        caseOpened.put("caseId", UUID.randomUUID().toString());
        caseOpened.put("transferId", UUID.randomUUID().toString());
        caseOpened.put("amount", "9000.00");
        caseOpened.put("priority", 900);
        caseOpened.put("reasonCode", "ML_UNCERTAIN");

        List<NotificationEventMapper.NotificationDraft> caseDrafts = mapper.map("risk.case.opened", caseOpened);
        assertThat(caseDrafts).hasSize(1);
        assertThat(caseDrafts.get(0).userId()).isEqualTo(analystId);
        assertThat(caseDrafts.get(0).type()).isEqualTo("REVIEW_CASE_OPENED");

        UUID requesterId = UUID.randomUUID();
        UUID payerId = UUID.randomUUID();
        ObjectNode expired = objectMapper.createObjectNode();
        expired.put("requestId", UUID.randomUUID().toString());
        expired.put("requesterId", requesterId.toString());
        expired.put("payerId", payerId.toString());

        List<NotificationEventMapper.NotificationDraft> expiredDrafts =
                mapper.map("transaction.payment_request.expired", expired);
        assertThat(expiredDrafts).hasSize(2);
        assertThat(expiredDrafts).extracting(NotificationEventMapper.NotificationDraft::userId)
                .containsExactlyInAnyOrder(requesterId, payerId);
    }

    @Test
    @DisplayName("SMTP failure marks email FAILED with backoff without throwing")
    @SuppressWarnings("unchecked")
    void testEmailDispatchFailureIsolation() {
        EmailLogRepository emailLogRepository = mock(EmailLogRepository.class);
        NotificationRepository notificationRepository = mock(NotificationRepository.class);
        JavaMailSender mailSender = mock(JavaMailSender.class);
        ObjectProvider<JavaMailSender> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mailSender);

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        NotificationMetrics metrics = new NotificationMetrics(registry);
        EmailDispatchService dispatchService = new EmailDispatchService(
                emailLogRepository, notificationRepository, provider, metrics, "no-reply@fintech.test", true);

        UUID notifId = UUID.randomUUID();
        Notification notif = new Notification(notifId, UUID.randomUUID(), "TRANSFER_COMPLETED",
                "Transfer sent", "Your transfer completed.", "{}", UUID.randomUUID());
        EmailLog log = new EmailLog(UUID.randomUUID(), notifId, "alice@fintech.test", EmailStatus.PENDING, null);
        Instant before = Instant.now();

        when(notificationRepository.findById(notifId)).thenReturn(Optional.of(notif));
        doThrow(new MailSendException("SMTP down")).when(mailSender).send(any(SimpleMailMessage.class));

        dispatchService.attemptSend(log);

        assertThat(log.getStatus()).isEqualTo(EmailStatus.FAILED);
        assertThat(log.getAttempts()).isEqualTo(1);
        assertThat(log.getFailureReason()).contains("SMTP down");
        assertThat(log.getNextAttemptAt()).isAfter(before.plusSeconds(20));
        assertThat(registry.counter("fintech_notifications_sent_total", "channel", "email", "outcome", "failed").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("Missing-contact PENDING email stays retryable and sends once contact email arrives")
    @SuppressWarnings("unchecked")
    void testMissingContactResolvesOnRetry() {
        EmailLogRepository emailLogRepository = mock(EmailLogRepository.class);
        NotificationRepository notificationRepository = mock(NotificationRepository.class);
        JavaMailSender mailSender = mock(JavaMailSender.class);
        ObjectProvider<JavaMailSender> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(mailSender);

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        NotificationMetrics metrics = new NotificationMetrics(registry);
        EmailDispatchService dispatchService = new EmailDispatchService(
                emailLogRepository, notificationRepository, contactRepository,
                provider, metrics, "no-reply@fintech.test", true, 5);

        UUID userId = UUID.randomUUID();
        UUID notifId = UUID.randomUUID();
        Notification notif = new Notification(notifId, userId, "TRANSFER_COMPLETED",
                "Funds received", "You received 10.00.", "{}", UUID.randomUUID());
        EmailLog log = new EmailLog(UUID.randomUUID(), notifId, "", EmailStatus.PENDING, "Awaiting contact");

        when(notificationRepository.findById(notifId)).thenReturn(Optional.of(notif));
        when(contactRepository.findById(userId)).thenReturn(Optional.empty());

        dispatchService.attemptSend(log);
        assertThat(log.getStatus()).isEqualTo(EmailStatus.PENDING);
        assertThat(log.getAttempts()).isEqualTo(1);

        when(contactRepository.findById(userId))
                .thenReturn(Optional.of(new NotificationContact(userId, "bob@fintech.test", "Bob", "CUSTOMER")));

        dispatchService.attemptSend(log);
        assertThat(log.getStatus()).isEqualTo(EmailStatus.SENT);
        assertThat(log.getRecipient()).isEqualTo("bob@fintech.test");
        assertThat(log.getAttempts()).isEqualTo(2);
    }

    @Test
    @DisplayName("Poison AMQP payload is rejected to DLQ without requeue")
    void testPoisonAmqpMessageRejected() {
        NotificationService notificationService = mock(NotificationService.class);
        NotificationEventListener listener = new NotificationEventListener(notificationService, objectMapper);

        assertThatThrownBy(() -> listener.onMessage("{not-valid-json"))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }
}
