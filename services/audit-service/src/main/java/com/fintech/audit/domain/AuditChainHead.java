package com.fintech.audit.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * Single-row anchor for serializing append-only SHA-256 hash chain writes across replicas.
 */
@Entity
@Table(name = "audit_chain_head", schema = "audit")
public class AuditChainHead {

    public static final short SINGLETON_ID = 1;
    public static final String GENESIS_HASH = "0000000000000000000000000000000000000000000000000000000000000000";

    @Id
    @Column(name = "id", nullable = false)
    private Short id = SINGLETON_ID;

    @Column(name = "last_hash", nullable = false, length = 64)
    private String lastHash = GENESIS_HASH;

    @Column(name = "last_seq", nullable = false)
    private long lastSeq = 0L;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    public AuditChainHead() {
    }

    public AuditChainHead(Short id, String lastHash) {
        this.id = id;
        this.lastHash = lastHash;
        this.lastSeq = 0L;
        this.updatedAt = Instant.now();
    }

    public Short getId() {
        return id;
    }

    public void setId(Short id) {
        this.id = id;
    }

    public String getLastHash() {
        return lastHash;
    }

    public void setLastHash(String lastHash) {
        this.lastHash = lastHash;
    }

    public long getLastSeq() {
        return lastSeq;
    }

    public void setLastSeq(long lastSeq) {
        this.lastSeq = lastSeq;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
