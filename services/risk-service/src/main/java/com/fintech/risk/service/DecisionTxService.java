package com.fintech.risk.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.outbox.EventEnvelope;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.risk.domain.Decision;
import com.fintech.risk.domain.ReviewCase;
import com.fintech.risk.domain.ReviewCaseStatus;
import com.fintech.risk.domain.RiskDecisionType;
import com.fintech.risk.dto.DecisionRequest;
import com.fintech.risk.dto.MlPredictResponse;
import com.fintech.risk.dto.RiskEvents;
import com.fintech.risk.repository.DecisionRepository;
import com.fintech.risk.repository.ReviewCaseRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.Session;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persists a {@link Decision}, optional {@link ReviewCase}, and associated transactional
 * outbox events in a single short DB transaction — strictly AFTER all HTTP calls
 * (ML Serving & evidence enrichment) have completed.
 *
 * <p>When {@code app.risk.review.max-open > 0} and the decision is {@code PENDING_REVIEW},
 * a transaction-scoped PostgreSQL advisory lock serializes the active-count check and insert
 * across all replicas so concurrent requests cannot overshoot the cap.
 */
@Service
public class DecisionTxService {

    /**
     * Arbitrary fixed 64-bit advisory lock key for serializing review-queue backpressure checks.
     */
    static final long REVIEW_QUEUE_LOCK_KEY = 790_057L;
    private static final List<ReviewCaseStatus> ACTIVE_STATUSES = List.of(ReviewCaseStatus.OPEN, ReviewCaseStatus.CLAIMED);

    private final DecisionRepository decisionRepository;
    private final ReviewCaseRepository reviewCaseRepository;
    private final OutboxService outboxService;
    private final ObjectMapper objectMapper;

    @PersistenceContext
    private EntityManager entityManager;

    private volatile Boolean isPostgres;

    @Value("${app.risk.policy.version:v2.3}")
    private String policyVersion = "v2.3";

    @Value("${app.risk.review.expiry-hours:24}")
    private long reviewExpiryHours = 24;

    @Value("${app.risk.review.max-open:500}")
    private long maxOpenCases = 500;

    @Value("${app.risk.review.retry-after-seconds:30}")
    private long retryAfterSeconds = 30;

    public DecisionTxService(DecisionRepository decisionRepository,
                             ReviewCaseRepository reviewCaseRepository,
                             OutboxService outboxService,
                             ObjectMapper objectMapper) {
        this.decisionRepository = decisionRepository;
        this.reviewCaseRepository = reviewCaseRepository;
        this.outboxService = outboxService;
        this.objectMapper = objectMapper;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Decision persistDecisionAndOptionalCase(DecisionRequest request,
                                                   DecisionPolicyEvaluator.PolicyResult policyResult,
                                                   MlPredictResponse mlResponse,
                                                   EvidenceEnrichmentClient.SnapshotResult snapshot) {
        // Enforce max-open atomically inside the write transaction for NEW PENDING_REVIEW decisions.
        if (policyResult.decision() == RiskDecisionType.PENDING_REVIEW && maxOpenCases > 0) {
            acquireReviewQueueLockIfPostgres();

            // If a concurrent duplicate transferId committed while waiting on the lock, return it instead of 503.
            Optional<Decision> existing = decisionRepository.findBySubjectId(request.transferId());
            if (existing.isPresent()) {
                return existing.get();
            }

            long openCount = reviewCaseRepository.countByStatusIn(ACTIVE_STATUSES);
            if (openCount >= maxOpenCases) {
                throw new DecisionService.ReviewQueueFullException(
                        retryAfterSeconds,
                        "Review queue is temporarily full (" + openCount + "/" + maxOpenCases + "); please retry later"
                );
            }
        }

        Instant now = Instant.now();

        Decision decision = new Decision();
        decision.setId(UUID.randomUUID());
        decision.setSubjectType("TRANSFER");
        decision.setSubjectId(request.transferId());
        decision.setSenderId(request.senderId());
        decision.setReceiverId(request.receiverId());
        decision.setAmount(request.amount());
        decision.setTransferType(request.type().trim().toUpperCase());
        decision.setBalanceRatio(policyResult.balanceRatio());
        decision.setFeaturesJson(toJson(request));
        decision.setDegraded(policyResult.degraded());
        decision.setScored(policyResult.scored());
        decision.setDecision(policyResult.decision());
        decision.setReasonCode(policyResult.reasonCode());
        decision.setPolicyVersion(policyVersion);

        if (mlResponse != null) {
            if (mlResponse.fraudProbability() != null) {
                decision.setMlProbability(BigDecimal.valueOf(mlResponse.fraudProbability()).setScale(6, RoundingMode.HALF_UP));
            }
            if (mlResponse.uncertainty() != null) {
                if (mlResponse.uncertainty().score() != null) {
                    decision.setMlUncertainty(BigDecimal.valueOf(mlResponse.uncertainty().score()).setScale(6, RoundingMode.HALF_UP));
                }
                if (mlResponse.uncertainty().predictionSet() != null) {
                    decision.setMlPredictionSet(toJson(mlResponse.uncertainty().predictionSet()));
                }
            }
            if (mlResponse.model() != null) {
                decision.setMlModelName(mlResponse.model().name());
                decision.setMlModelVersion(mlResponse.model().version());
            }
            if (mlResponse.explanations() != null) {
                decision.setMlExplanationsJson(toJson(mlResponse.explanations()));
            }
            if (mlResponse.inferenceMs() != null) {
                decision.setMlInferenceMs(BigDecimal.valueOf(mlResponse.inferenceMs()).setScale(3, RoundingMode.HALF_UP));
            }
        }

        // Flush immediately so any concurrent unique subject_id race fails inside this transaction
        decision = decisionRepository.saveAndFlush(decision);

        outboxService.enqueue(new EventEnvelope<>(
                UUID.randomUUID(),
                "risk.decision.made",
                now,
                CorrelationContext.getCorrelationId(),
                new EventEnvelope.Actor("risk-service", "SERVICE"),
                new EventEnvelope.Resource("DECISION", decision.getId()),
                new RiskEvents.DecisionMadeEvent(
                        decision.getId(),
                        decision.getSubjectId(),
                        decision.getSenderId(),
                        decision.getReceiverId(),
                        decision.getAmount(),
                        decision.getTransferType(),
                        decision.getDecision().name(),
                        decision.getReasonCode() != null ? decision.getReasonCode().name() : null,
                        decision.isDegraded(),
                        decision.isScored(),
                        decision.getMlModelVersion(),
                        decision.getPolicyVersion(),
                        now
                )
        ));

        if (policyResult.decision() == RiskDecisionType.PENDING_REVIEW) {
            ReviewCase reviewCase = new ReviewCase();
            reviewCase.setId(UUID.randomUUID());
            reviewCase.setDecision(decision);
            reviewCase.setTransferId(request.transferId());
            reviewCase.setSenderId(request.senderId());
            reviewCase.setReceiverId(request.receiverId());
            reviewCase.setAmount(request.amount());
            reviewCase.setTransferType(decision.getTransferType());
            reviewCase.setStatus(ReviewCaseStatus.OPEN);
            reviewCase.setPriority(DecisionPolicyEvaluator.computePriority(policyResult.balanceRatio(), policyResult.degraded()));
            reviewCase.setSnapshotJson(snapshot != null ? snapshot.snapshotJson() : "{}");
            reviewCase.setSnapshotPartial(snapshot == null || snapshot.partial());
            reviewCase.setDeadline(now.plus(reviewExpiryHours, ChronoUnit.HOURS));
            reviewCase = reviewCaseRepository.saveAndFlush(reviewCase);

            outboxService.enqueue(new EventEnvelope<>(
                    UUID.randomUUID(),
                    "risk.case.opened",
                    now,
                    CorrelationContext.getCorrelationId(),
                    new EventEnvelope.Actor("risk-service", "SERVICE"),
                    new EventEnvelope.Resource("REVIEW_CASE", reviewCase.getId()),
                    new RiskEvents.NewCaseOpenedEvent(
                            reviewCase.getId(),
                            decision.getId(),
                            reviewCase.getTransferId(),
                            reviewCase.getSenderId(),
                            reviewCase.getReceiverId(),
                            reviewCase.getAmount(),
                            reviewCase.getPriority(),
                            decision.getReasonCode() != null ? decision.getReasonCode().name() : null,
                            reviewCase.getDeadline(),
                            now
                    )
            ));
        }

        return decision;
    }

    private void acquireReviewQueueLockIfPostgres() {
        if (entityManager == null) {
            return;
        }
        Boolean pg = this.isPostgres;
        if (pg == null) {
            pg = detectPostgres();
            this.isPostgres = pg;
        }
        if (pg) {
            entityManager.createNativeQuery("SELECT pg_advisory_xact_lock(:key)")
                    .setParameter("key", REVIEW_QUEUE_LOCK_KEY)
                    .getSingleResult();
        }
    }

    private boolean detectPostgres() {
        try {
            Session session = entityManager.unwrap(Session.class);
            Boolean detected = session.doReturningWork(conn -> {
                String product = conn.getMetaData().getDatabaseProductName();
                return product != null && product.toLowerCase().contains("postgresql");
            });
            return Boolean.TRUE.equals(detected);
        } catch (Exception ex) {
            return false;
        }
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }
}
