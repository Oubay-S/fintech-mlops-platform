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
@Table(name = "wallets", schema = "transaction")
public class Wallet {

    @Id
    private UUID id;

    @Column(name = "user_id", nullable = false, unique = true)
    private UUID userId;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal balance;

    @Column(name = "held_amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal heldAmount;

    @Enumerated(EnumType.STRING)
    @Column(name = "owner_status", nullable = false, length = 32)
    private AccountStatus ownerStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "owner_kind", nullable = false, length = 32)
    private AccountKind ownerKind;

    @Column(name = "owner_display_name", length = 255)
    private String ownerDisplayName;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public Wallet() {
    }

    public Wallet(UUID id, UUID userId, BigDecimal balance, BigDecimal heldAmount,
                  AccountStatus ownerStatus, AccountKind ownerKind, String ownerDisplayName) {
        this.id = id != null ? id : UUID.randomUUID();
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        this.balance = (balance != null ? balance : BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        this.heldAmount = (heldAmount != null ? heldAmount : BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        this.ownerStatus = ownerStatus != null ? ownerStatus : AccountStatus.ACTIVE;
        this.ownerKind = ownerKind != null ? ownerKind : AccountKind.PERSONAL;
        this.ownerDisplayName = ownerDisplayName;
        this.createdAt = Instant.now();
        this.updatedAt = Instant.now();
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (balance == null) {
            balance = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        } else {
            balance = balance.setScale(2, RoundingMode.HALF_UP);
        }
        if (heldAmount == null) {
            heldAmount = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        } else {
            heldAmount = heldAmount.setScale(2, RoundingMode.HALF_UP);
        }
        if (ownerStatus == null) {
            ownerStatus = AccountStatus.ACTIVE;
        }
        if (ownerKind == null) {
            ownerKind = AccountKind.PERSONAL;
        }
        if (createdAt == null) {
            createdAt = Instant.now();
        }
        updatedAt = Instant.now();
    }

    @PreUpdate
    protected void onUpdate() {
        if (balance != null) {
            balance = balance.setScale(2, RoundingMode.HALF_UP);
        }
        if (heldAmount != null) {
            heldAmount = heldAmount.setScale(2, RoundingMode.HALF_UP);
        }
        updatedAt = Instant.now();
    }

    /**
     * Invariant rule: Available balance is balance minus held amount.
     */
    public BigDecimal getAvailableBalance() {
        BigDecimal b = balance != null ? balance : BigDecimal.ZERO;
        BigDecimal h = heldAmount != null ? heldAmount : BigDecimal.ZERO;
        return b.subtract(h).setScale(2, RoundingMode.HALF_UP);
    }

    // Getters and Setters

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public UUID getUserId() {
        return userId;
    }

    public void setUserId(UUID userId) {
        this.userId = userId;
    }

    public BigDecimal getBalance() {
        return balance;
    }

    public void setBalance(BigDecimal balance) {
        this.balance = balance != null ? balance.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    }

    public BigDecimal getHeldAmount() {
        return heldAmount;
    }

    public void setHeldAmount(BigDecimal heldAmount) {
        this.heldAmount = heldAmount != null ? heldAmount.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
    }

    public AccountStatus getOwnerStatus() {
        return ownerStatus;
    }

    public void setOwnerStatus(AccountStatus ownerStatus) {
        this.ownerStatus = ownerStatus;
    }

    public AccountKind getOwnerKind() {
        return ownerKind;
    }

    public void setOwnerKind(AccountKind ownerKind) {
        this.ownerKind = ownerKind;
    }

    public String getOwnerDisplayName() {
        return ownerDisplayName;
    }

    public void setOwnerDisplayName(String ownerDisplayName) {
        this.ownerDisplayName = ownerDisplayName;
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
