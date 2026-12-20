package com.fintech.risk.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "case_access_log", schema = "risk")
public class CaseAccessLog {

    @Id
    private UUID id;

    @Column(name = "case_id", nullable = false)
    private UUID caseId;

    @Column(name = "analyst_id", nullable = false)
    private UUID analystId;

    @Column(name = "accessed_at", nullable = false, updatable = false)
    private Instant accessedAt;

    public CaseAccessLog() {
    }

    public CaseAccessLog(UUID id, UUID caseId, UUID analystId, Instant accessedAt) {
        this.id = id != null ? id : UUID.randomUUID();
        this.caseId = caseId;
        this.analystId = analystId;
        this.accessedAt = accessedAt != null ? accessedAt : Instant.now();
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (accessedAt == null) {
            accessedAt = Instant.now();
        }
    }

    public UUID getId() {
        return id;
    }

    public UUID getCaseId() {
        return caseId;
    }

    public UUID getAnalystId() {
        return analystId;
    }

    public Instant getAccessedAt() {
        return accessedAt;
    }
}
