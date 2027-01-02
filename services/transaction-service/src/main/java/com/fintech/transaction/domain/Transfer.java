package com.fintech.transaction.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "transfers", schema = "transaction")
public class Transfer {

    @Id
    private UUID id;

    @Column(name = "sender_id", nullable = false)
    private UUID senderId;

    @Column(name = "receiver_id", nullable = false)
    private UUID receiverId;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private TransferType type;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private TransferStatus status;

    @Enumerated(EnumType.STRING)
    @Column(name = "rejection_reason", length = 64)
    private RejectionReason rejectionReason;

    @Column(name = "decision_id")
    private UUID decisionId;

    @Column(name = "payment_request_id")
    private UUID paymentRequestId;

    @Column(nullable = false)
    private boolean degraded;

    @Column(name = "sender_old_balance", precision = 19, scale = 2)
    private BigDecimal senderOldBalance;

    @Column(name = "receiver_old_balance", precision = 19, scale = 2)
    private BigDecimal receiverOldBalance;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public Transfer() {
    }

    public Transfer(UUID id, UUID senderId, UUID receiverId, BigDecimal amount, TransferType type, TransferStatus status) {
        this.id = id != null ? id : UUID.randomUUID();
        this.senderId = Objects.requireNonNull(senderId, "senderId must not be null");
        this.receiverId = Objects.requireNonNull(receiverId, "receiverId must not be null");
        this.amount = Objects.requireNonNull(amount, "amount must not be null").setScale(2, RoundingMode.HALF_UP);
        this.type = type != null ? type : TransferType.TRANSFER;
        this.status = status != null ? status : TransferStatus.PROCESSING;
        this.degraded = false;
        this.createdAt = Instant.now();
        this.updatedAt = Instant.now();
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (amount != null) {
            amount = amount.setScale(2, RoundingMode.HALF_UP);
        }
        if (status == null) {
            status = TransferStatus.PROCESSING;
        }
        if (type == null) {
            type = TransferType.TRANSFER;
        }
        if (createdAt == null) {
            createdAt = Instant.now();
        }
        updatedAt = Instant.now();
    }

    @PreUpdate
    protected void onUpdate() {
        if (amount != null) {
            amount = amount.setScale(2, RoundingMode.HALF_UP);
        }
        updatedAt = Instant.now();
    }

    // Getters and Setters

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public UUID getSenderId() {
        return senderId;
    }

    public void setSenderId(UUID senderId) {
        this.senderId = senderId;
    }

    public UUID getReceiverId() {
        return receiverId;
    }

    public void setReceiverId(UUID receiverId) {
        this.receiverId = receiverId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount != null ? amount.setScale(2, RoundingMode.HALF_UP) : null;
    }

    public TransferType getType() {
        return type;
    }

    public void setType(TransferType type) {
        this.type = type;
    }

    public TransferStatus getStatus() {
        return status;
    }

    public void setStatus(TransferStatus status) {
        this.status = status;
    }

    public RejectionReason getRejectionReason() {
        return rejectionReason;
    }

    public void setRejectionReason(RejectionReason rejectionReason) {
        this.rejectionReason = rejectionReason;
    }

    public UUID getDecisionId() {
        return decisionId;
    }

    public void setDecisionId(UUID decisionId) {
        this.decisionId = decisionId;
    }

    public UUID getPaymentRequestId() {
        return paymentRequestId;
    }

    public void setPaymentRequestId(UUID paymentRequestId) {
        this.paymentRequestId = paymentRequestId;
    }

    public boolean isDegraded() {
        return degraded;
    }

    public void setDegraded(boolean degraded) {
        this.degraded = degraded;
    }

    public BigDecimal getSenderOldBalance() {
        return senderOldBalance;
    }

    public void setSenderOldBalance(BigDecimal senderOldBalance) {
        this.senderOldBalance = senderOldBalance != null ? senderOldBalance.setScale(2, RoundingMode.HALF_UP) : null;
    }

    public BigDecimal getReceiverOldBalance() {
        return receiverOldBalance;
    }

    public void setReceiverOldBalance(BigDecimal receiverOldBalance) {
        this.receiverOldBalance = receiverOldBalance != null ? receiverOldBalance.setScale(2, RoundingMode.HALF_UP) : null;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
