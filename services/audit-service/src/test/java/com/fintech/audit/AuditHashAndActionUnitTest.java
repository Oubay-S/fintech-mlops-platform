package com.fintech.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.audit.domain.AuditChainHead;
import com.fintech.audit.service.AuditActionNormalizer;
import com.fintech.audit.service.AuditEventListener;
import com.fintech.audit.service.AuditHashCalculator;
import com.fintech.audit.service.AuditService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class AuditHashAndActionUnitTest {

    @Test
    @DisplayName("Action normalizer maps dot-notation and legacy PascalCase event types to canonical UPPER_SNAKE")
    void testActionNormalization() {
        assertThat(AuditActionNormalizer.normalize("auth.user.registered")).isEqualTo("USER_REGISTERED");
        assertThat(AuditActionNormalizer.normalize("UserRegistered")).isEqualTo("USER_REGISTERED");
        assertThat(AuditActionNormalizer.normalize("auth.login.succeeded")).isEqualTo("LOGIN_SUCCESS");
        assertThat(AuditActionNormalizer.normalize("auth.login.success")).isEqualTo("LOGIN_SUCCESS");
        assertThat(AuditActionNormalizer.normalize("LoginSucceeded")).isEqualTo("LOGIN_SUCCESS");
        assertThat(AuditActionNormalizer.normalize("LoginSuccess")).isEqualTo("LOGIN_SUCCESS");
        assertThat(AuditActionNormalizer.normalize("transaction.transfer.created")).isEqualTo("TRANSFER_CREATED");
        assertThat(AuditActionNormalizer.normalize("TransferCreated")).isEqualTo("TRANSFER_CREATED");
        assertThat(AuditActionNormalizer.normalize("customer.receiver.lookedup")).isEqualTo("RECEIVER_LOOKUP");
        assertThat(AuditActionNormalizer.normalize("customer.account.status-changed")).isEqualTo("ACCOUNT_STATUS_CHANGED");
        assertThat(AuditActionNormalizer.normalize("transaction.transfer.review_queued")).isEqualTo("TRANSFER_SENT_TO_REVIEW");
        assertThat(AuditActionNormalizer.normalize("risk.case.decided")).isEqualTo("CASE_DECIDED");
        assertThat(AuditActionNormalizer.normalize("custom.domain.event-x")).isEqualTo("CUSTOM_DOMAIN_EVENT_X");
    }

    @Test
    @DisplayName("SHA-256 hash calculator is deterministic and sensitive to field tampering")
    void testHashDeterminismAndTamperSensitivity() {
        UUID eventId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        Instant ts = Instant.parse("2026-12-22T10:00:00.123456Z");

        String h1 = AuditHashCalculator.compute(
                AuditChainHead.GENESIS_HASH, eventId, ts, actorId, "CUSTOMER", null,
                "TRANSFER_COMPLETED", "TRANSFER", "res-1", "corr-1", "{\"amount\":\"10.00\"}");
        String h2 = AuditHashCalculator.compute(
                AuditChainHead.GENESIS_HASH, eventId, ts, actorId, "CUSTOMER", null,
                "TRANSFER_COMPLETED", "TRANSFER", "res-1", "corr-1", "{\"amount\":\"10.00\"}");
        String tampered = AuditHashCalculator.compute(
                AuditChainHead.GENESIS_HASH, eventId, ts, actorId, "CUSTOMER", null,
                "TRANSFER_COMPLETED", "TRANSFER", "res-1", "corr-1", "{\"amount\":\"99.00\"}");

        assertThat(h1).hasSize(64).isEqualTo(h2).isNotEqualTo(tampered);

        // null vs empty string must hash differently
        String withNull = AuditHashCalculator.compute(
                AuditChainHead.GENESIS_HASH, eventId, ts, actorId, null, null,
                "TRANSFER_COMPLETED", "TRANSFER", "res-1", "corr-1", "{}");
        String withEmpty = AuditHashCalculator.compute(
                AuditChainHead.GENESIS_HASH, eventId, ts, actorId, "", "",
                "TRANSFER_COMPLETED", "TRANSFER", "res-1", "corr-1", "{}");
        assertThat(withNull).isNotEqualTo(withEmpty);

        // Delimiter injection across fields must hash differently
        String boundaryA = AuditHashCalculator.compute(
                AuditChainHead.GENESIS_HASH, eventId, ts, actorId, "A\nB", "C",
                "TRANSFER_COMPLETED", "TRANSFER", "res-1", "corr-1", "{}");
        String boundaryB = AuditHashCalculator.compute(
                AuditChainHead.GENESIS_HASH, eventId, ts, actorId, "A", "B\nC",
                "TRANSFER_COMPLETED", "TRANSFER", "res-1", "corr-1", "{}");
        assertThat(boundaryA).isNotEqualTo(boundaryB);
    }

    @Test
    @DisplayName("Poison AMQP payload is rejected to DLQ without requeue")
    void testPoisonAmqpMessageRejected() {
        AuditService auditService = mock(AuditService.class);
        AuditEventListener listener = new AuditEventListener(auditService, new ObjectMapper());

        assertThatThrownBy(() -> listener.onMessage("not-json"))
                .isInstanceOf(AmqpRejectAndDontRequeueException.class);
    }
}
