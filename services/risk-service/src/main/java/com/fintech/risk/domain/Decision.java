package com.fintech.risk.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "decisions", schema = "risk")
public class Decision {

    @Id
    private UUID id;

    @Column(name = "subject_type", nullable = false, length = 32)
    private String subjectType = "TRANSFER";

    @Column(name = "subject_id", nullable = false, unique = true)
    private UUID subjectId;

    @Column(name = "sender_id", nullable = false)
    private UUID senderId;

    @Column(name = "receiver_id", nullable = false)
    private UUID receiverId;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(name = "transfer_type", nullable = false, length = 32)
    private String transferType;

    @Column(name = "balance_ratio", precision = 10, scale = 6)
    private BigDecimal balanceRatio;

    @Column(name = "features_json", nullable = false, columnDefinition = "TEXT")
    private String featuresJson;

    @Column(name = "ml_probability", precision = 10, scale = 6)
    private BigDecimal mlProbability;

    @Column(name = "ml_uncertainty", precision = 10, scale = 6)
    private BigDecimal mlUncertainty;

    @Column(name = "ml_prediction_set", length = 64)
    private String mlPredictionSet;

    @Column(name = "ml_model_name", length = 128)
    private String mlModelName;

    @Column(name = "ml_model_version", length = 64)
    private String mlModelVersion;

    @Column(name = "ml_explanations_json", columnDefinition = "TEXT")
    private String mlExplanationsJson;

    @Column(name = "ml_inference_ms", precision = 10, scale = 3)
    private BigDecimal mlInferenceMs;

    @Column(nullable = false)
    private boolean degraded;

    @Column(nullable = false)
    private boolean scored;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private RiskDecisionType decision;

    @Enumerated(EnumType.STRING)
    @Column(name = "reason_code", length = 64)
    private DecisionReasonCode reasonCode;

    @Column(name = "policy_version", nullable = false, length = 32)
    private String policyVersion;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    public Decision() {
    }

    @PrePersist
    protected void onCreate() {
        if (id == null) {
            id = UUID.randomUUID();
        }
        if (subjectType == null) {
            subjectType = "TRANSFER";
        }
        if (amount != null) {
            amount = amount.setScale(2, RoundingMode.HALF_UP);
        }
        if (createdAt == null) {
            createdAt = Instant.now();
        }
    }

    // Getters and Setters

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public String getSubjectType() {
        return subjectType;
    }

    public void setSubjectType(String subjectType) {
        this.subjectType = subjectType;
    }

    public UUID getSubjectId() {
        return subjectId;
    }

    public void setSubjectId(UUID subjectId) {
        this.subjectId = subjectId;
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

    public String getTransferType() {
        return transferType;
    }

    public void setTransferType(String transferType) {
        this.transferType = transferType;
    }

    public BigDecimal getBalanceRatio() {
        return balanceRatio;
    }

    public void setBalanceRatio(BigDecimal balanceRatio) {
        this.balanceRatio = balanceRatio;
    }

    public String getFeaturesJson() {
        return featuresJson;
    }

    public void setFeaturesJson(String featuresJson) {
        this.featuresJson = featuresJson;
    }

    public BigDecimal getMlProbability() {
        return mlProbability;
    }

    public void setMlProbability(BigDecimal mlProbability) {
        this.mlProbability = mlProbability;
    }

    public BigDecimal getMlUncertainty() {
        return mlUncertainty;
    }

    public void setMlUncertainty(BigDecimal mlUncertainty) {
        this.mlUncertainty = mlUncertainty;
    }

    public String getMlPredictionSet() {
        return mlPredictionSet;
    }

    public void setMlPredictionSet(String mlPredictionSet) {
        this.mlPredictionSet = mlPredictionSet;
    }

    public String getMlModelName() {
        return mlModelName;
    }

    public void setMlModelName(String mlModelName) {
        this.mlModelName = mlModelName;
    }

    public String getMlModelVersion() {
        return mlModelVersion;
    }

    public void setMlModelVersion(String mlModelVersion) {
        this.mlModelVersion = mlModelVersion;
    }

    public String getMlExplanationsJson() {
        return mlExplanationsJson;
    }

    public void setMlExplanationsJson(String mlExplanationsJson) {
        this.mlExplanationsJson = mlExplanationsJson;
    }

    public BigDecimal getMlInferenceMs() {
        return mlInferenceMs;
    }

    public void setMlInferenceMs(BigDecimal mlInferenceMs) {
        this.mlInferenceMs = mlInferenceMs;
    }

    public boolean isDegraded() {
        return degraded;
    }

    public void setDegraded(boolean degraded) {
        this.degraded = degraded;
    }

    public boolean isScored() {
        return scored;
    }

    public void setScored(boolean scored) {
        this.scored = scored;
    }

    public RiskDecisionType getDecision() {
        return decision;
    }

    public void setDecision(RiskDecisionType decision) {
        this.decision = decision;
    }

    public DecisionReasonCode getReasonCode() {
        return reasonCode;
    }

    public void setReasonCode(DecisionReasonCode reasonCode) {
        this.reasonCode = reasonCode;
    }

    public String getPolicyVersion() {
        return policyVersion;
    }

    public void setPolicyVersion(String policyVersion) {
        this.policyVersion = policyVersion;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }
}
