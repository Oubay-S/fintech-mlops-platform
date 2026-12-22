package com.fintech.audit.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * Append-only, SHA-256 hash-chained audit record.
 * Database triggers block UPDATE and DELETE on PostgreSQL; no mutating methods are exposed in repositories or APIs.
 */
@Entity
@Table(name = "audit_events", schema = "audit")
public class AuditEvent {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "chain_seq", nullable = false, unique = true, updatable = false)
    private long chainSeq;

    @Column(name = "event_id", nullable = false, unique = true, updatable = false)
    private UUID eventId;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @Column(name = "actor_id", updatable = false)
    private UUID actorId;

    @Column(name = "actor_role", length = 32, updatable = false)
    private String actorRole;

    @Column(name = "actor_label", length = 128, updatable = false)
    private String actorLabel;

    @Column(name = "action", nullable = false, length = 100, updatable = false)
    private String action;

    @Column(name = "resource_type", length = 64, updatable = false)
    private String resourceType;

    @Column(name = "resource_id", length = 128, updatable = false)
    private String resourceId;

    @Column(name = "correlation_id", length = 128, updatable = false)
    private String correlationId;

    @Column(name = "details_json", nullable = false, columnDefinition = "TEXT", updatable = false)
    private String detailsJson;

    @Column(name = "prev_hash", nullable = false, length = 64, updatable = false)
    private String prevHash;

    @Column(name = "hash", nullable = false, length = 64, updatable = false)
    private String hash;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public AuditEvent() {
    }

    public AuditEvent(UUID id,
                      long chainSeq,
                      UUID eventId,
                      Instant occurredAt,
                      UUID actorId,
                      String actorRole,
                      String actorLabel,
                      String action,
                      String resourceType,
                      String resourceId,
                      String correlationId,
                      String detailsJson,
                      String prevHash,
                      String hash,
                      Instant createdAt) {
        this.id = id;
        this.chainSeq = chainSeq;
        this.eventId = eventId;
        this.occurredAt = occurredAt;
        this.actorId = actorId;
        this.actorRole = actorRole;
        this.actorLabel = actorLabel;
        this.action = action;
        this.resourceType = resourceType;
        this.resourceId = resourceId;
        this.correlationId = correlationId;
        this.detailsJson = detailsJson;
        this.prevHash = prevHash;
        this.hash = hash;
        this.createdAt = createdAt;
    }

    public UUID getId() {
        return id;
    }

    public long getChainSeq() {
        return chainSeq;
    }

    public UUID getEventId() {
        return eventId;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }

    public UUID getActorId() {
        return actorId;
    }

    public String getActorRole() {
        return actorRole;
    }

    public String getActorLabel() {
        return actorLabel;
    }

    public String getAction() {
        return action;
    }

    public String getResourceType() {
        return resourceType;
    }

    public String getResourceId() {
        return resourceId;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public String getDetailsJson() {
        return detailsJson;
    }

    public String getPrevHash() {
        return prevHash;
    }

    public String getHash() {
        return hash;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
