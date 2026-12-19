package com.fintech.risk.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Dedicated transactional HTTP command outbox row guaranteeing reliable, at-least-once
 * delivery of analyst/expiry review outcomes to transaction-service
 * ({@code POST /internal/transfers/{transferId}/review-outcome}).
 */
@Entity
@Table(name = "review_outcome_outbox", schema = "risk")
public class ReviewOutcomeOutbox {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, unique = true)
    private UUID eventId;

    @Column(name = "transfer_id", nullable = false)
    private UUID transferId;

    @Column(name = "case_id", nullable = false)
    private UUID caseId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private ReviewResolution outcome;

    @Column(name = "correlation_id", length = 128)
    private String correlationId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "delivered_at")
    private Instant deliveredAt;

    @Column(nullable = false)
    private int attempts = 0;

    @Column(name = "next_attempt_at", nullable = false)
    private Instant nextAttemptAt = Instant.now();

    public ReviewOutcomeOutbox() {
    }

    public ReviewOutcomeOutbox(UUID eventId, UUID transferId, UUID caseId, ReviewResolution outcome, String correlationId) {
        this.eventId = eventId != null ? eventId : UUID.randomUUID();
        this.transferId = transferId;
        this.caseId = caseId;
        this.outcome = outcome;
        this.correlationId = correlationId;
        this.createdAt = Instant.now();
        this.attempts = 0;
        this.nextAttemptAt = this.createdAt;
    }

    public Long getId() {
        return id;
    }

    public UUID getEventId() {
        return eventId;
    }

    public UUID getTransferId() {
        return transferId;
    }

    public UUID getCaseId() {
        return caseId;
    }

    public ReviewResolution getOutcome() {
        return outcome;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getDeliveredAt() {
        return deliveredAt;
    }

    public void setDeliveredAt(Instant deliveredAt) {
        this.deliveredAt = deliveredAt;
    }

    public int getAttempts() {
        return attempts;
    }

    public void setAttempts(int attempts) {
        this.attempts = attempts;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public void setNextAttemptAt(Instant nextAttemptAt) {
        this.nextAttemptAt = nextAttemptAt;
    }
}
