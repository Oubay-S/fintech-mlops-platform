package com.fintech.risk.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.outbox.EventEnvelope;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.risk.domain.CaseAccessLog;
import com.fintech.risk.domain.DecisionReasonCode;
import com.fintech.risk.domain.ReviewCase;
import com.fintech.risk.domain.ReviewCaseStatus;
import com.fintech.risk.domain.ReviewOutcomeOutbox;
import com.fintech.risk.domain.ReviewResolution;
import com.fintech.risk.domain.RiskDecisionType;
import com.fintech.risk.dto.CaseDecisionRequest;
import com.fintech.risk.dto.ReviewCaseResponse;
import com.fintech.risk.dto.RiskEvents;
import com.fintech.risk.dto.RiskStatsResponse;
import com.fintech.risk.metrics.RiskMetrics;
import com.fintech.risk.repository.CaseAccessLogRepository;
import com.fintech.risk.repository.DecisionRepository;
import com.fintech.risk.repository.ReviewCaseRepository;
import com.fintech.risk.repository.ReviewOutcomeOutboxRepository;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class ReviewCaseService {

    private static final Logger log = LoggerFactory.getLogger(ReviewCaseService.class);
    private static final List<ReviewCaseStatus> ACTIVE_STATUSES = List.of(ReviewCaseStatus.OPEN, ReviewCaseStatus.CLAIMED);

    private final ReviewCaseRepository reviewCaseRepository;
    private final DecisionRepository decisionRepository;
    private final CaseAccessLogRepository accessLogRepository;
    private final ReviewOutcomeOutboxRepository reviewOutcomeOutboxRepository;
    private final OutboxService outboxService;
    private final EvidenceEnrichmentClient enrichmentClient;
    private final MlServingClient mlServingClient;
    private final ObjectMapper objectMapper;
    private final RiskMetrics riskMetrics;
    private final TransactionTemplate txTemplate;
    private final TransactionTemplate readOnlyTxTemplate;

    @Autowired
    public ReviewCaseService(ReviewCaseRepository reviewCaseRepository,
                             DecisionRepository decisionRepository,
                             CaseAccessLogRepository accessLogRepository,
                             ReviewOutcomeOutboxRepository reviewOutcomeOutboxRepository,
                             OutboxService outboxService,
                             EvidenceEnrichmentClient enrichmentClient,
                             MlServingClient mlServingClient,
                             ObjectMapper objectMapper,
                             ObjectProvider<RiskMetrics> riskMetricsProvider,
                             ObjectProvider<PlatformTransactionManager> transactionManagerProvider) {
        this.reviewCaseRepository = reviewCaseRepository;
        this.decisionRepository = decisionRepository;
        this.accessLogRepository = accessLogRepository;
        this.reviewOutcomeOutboxRepository = reviewOutcomeOutboxRepository;
        this.outboxService = outboxService;
        this.enrichmentClient = enrichmentClient;
        this.mlServingClient = mlServingClient;
        this.objectMapper = objectMapper;
        this.riskMetrics = riskMetricsProvider != null ? riskMetricsProvider.getIfAvailable() : null;
        PlatformTransactionManager txManager = transactionManagerProvider != null
                ? transactionManagerProvider.getIfAvailable() : null;
        if (txManager != null) {
            this.txTemplate = new TransactionTemplate(txManager);
            this.readOnlyTxTemplate = new TransactionTemplate(txManager);
            this.readOnlyTxTemplate.setReadOnly(true);
        } else {
            this.txTemplate = null;
            this.readOnlyTxTemplate = null;
        }
    }

    @Transactional(readOnly = true)
    public Page<ReviewCaseResponse> listCases(ReviewCaseStatus status,
                                              Integer minPriority,
                                              Instant deadlineBefore,
                                              BigDecimal minAmount,
                                              BigDecimal maxAmount,
                                              Pageable pageable) {
        Specification<ReviewCase> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (status != null) {
                predicates.add(cb.equal(root.get("status"), status));
            }
            if (minPriority != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("priority"), minPriority));
            }
            if (deadlineBefore != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("deadline"), deadlineBefore));
            }
            if (minAmount != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("amount"), minAmount));
            }
            if (maxAmount != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("amount"), maxAmount));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        Pageable sorted = pageable.getSort().isSorted()
                ? pageable
                : PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
                Sort.by(Sort.Order.desc("priority"), Sort.Order.asc("deadline")));

        // Omit snapshot evidence from queue listing so full proof is accessible ONLY via audited GET /risk/cases/{id}
        return reviewCaseRepository.findAll(spec, sorted)
                .map(rc -> ReviewCaseResponse.from(rc, null));
    }

    private record EnrichmentTarget(String snapshotJson, UUID senderId, UUID receiverId, boolean partial) {
    }

    /**
     * Reads full case evidence for an analyst/admin.
     * Re-enriches partial snapshots OUTSIDE any database transaction so slow downstream calls
     * never hold DB connections, then persists any refreshed snapshot together with the
     * immutable {@link CaseAccessLog} row and {@code risk.case.viewed} audit event atomically.
     */
    public ReviewCaseResponse viewCase(UUID caseId, UUID analystId) {
        EnrichmentTarget target = readOnlyTxTemplate != null
                ? readOnlyTxTemplate.execute(status -> loadEnrichmentTarget(caseId))
                : loadEnrichmentTarget(caseId);

        EvidenceEnrichmentClient.SnapshotResult enriched = null;
        if (target != null && target.partial()) {
            enriched = enrichmentClient.reEnrichSnapshot(
                    target.snapshotJson(), target.senderId(), target.receiverId()
            );
        }

        final EvidenceEnrichmentClient.SnapshotResult finalEnriched = enriched;
        return txTemplate != null
                ? txTemplate.execute(status -> finalizeViewCase(caseId, analystId, finalEnriched))
                : finalizeViewCase(caseId, analystId, finalEnriched);
    }

    private EnrichmentTarget loadEnrichmentTarget(UUID caseId) {
        ReviewCase rc = reviewCaseRepository.findById(caseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Review case not found: " + caseId));
        return new EnrichmentTarget(rc.getSnapshotJson(), rc.getSenderId(), rc.getReceiverId(), rc.isSnapshotPartial());
    }

    private ReviewCaseResponse finalizeViewCase(UUID caseId,
                                                UUID analystId,
                                                EvidenceEnrichmentClient.SnapshotResult enriched) {
        ReviewCase rc = reviewCaseRepository.findById(caseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Review case not found: " + caseId));

        if (enriched != null && rc.isSnapshotPartial()) {
            rc.setSnapshotJson(enriched.snapshotJson());
            rc.setSnapshotPartial(enriched.partial());
            rc = reviewCaseRepository.save(rc);
        }

        Instant now = Instant.now();
        accessLogRepository.save(new CaseAccessLog(UUID.randomUUID(), rc.getId(), analystId, now));

        outboxService.enqueue(new EventEnvelope<>(
                UUID.randomUUID(),
                "risk.case.viewed",
                now,
                CorrelationContext.getCorrelationId(),
                new EventEnvelope.Actor(analystId, "ANALYST"),
                new EventEnvelope.Resource("REVIEW_CASE", rc.getId()),
                new RiskEvents.CaseViewedEvent(rc.getId(), rc.getTransferId(), analystId, now)
        ));

        return ReviewCaseResponse.from(rc, parseJson(rc.getSnapshotJson()));
    }

    @Transactional
    public ReviewCaseResponse claimCase(UUID caseId, UUID analystId) {
        ReviewCase rc = reviewCaseRepository.findByIdForUpdate(caseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Review case not found: " + caseId));

        if (rc.getStatus() == ReviewCaseStatus.CLAIMED) {
            if (analystId.equals(rc.getClaimedBy())) {
                return ReviewCaseResponse.from(rc, parseJson(rc.getSnapshotJson()));
            }
            throw new BusinessException(ErrorCode.CASE_ALREADY_CLAIMED,
                    "Review case is already claimed by another analyst");
        }
        if (rc.getStatus() != ReviewCaseStatus.OPEN) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Review case cannot be claimed in status: " + rc.getStatus());
        }

        rc.setStatus(ReviewCaseStatus.CLAIMED);
        rc.setClaimedBy(analystId);
        rc.setClaimedAt(Instant.now());
        rc = reviewCaseRepository.save(rc);
        log.info("Analyst {} claimed review case {}", analystId, caseId);
        return ReviewCaseResponse.from(rc, parseJson(rc.getSnapshotJson()));
    }

    @Transactional
    public ReviewCaseResponse releaseCase(UUID caseId, UUID analystId) {
        ReviewCase rc = reviewCaseRepository.findByIdForUpdate(caseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Review case not found: " + caseId));

        if (rc.getStatus() != ReviewCaseStatus.CLAIMED) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Review case is not currently claimed (status=" + rc.getStatus() + ")");
        }
        if (!analystId.equals(rc.getClaimedBy())) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "Only the analyst holding the claim can release this review case");
        }

        rc.setStatus(ReviewCaseStatus.OPEN);
        rc.setClaimedBy(null);
        rc.setClaimedAt(null);
        rc = reviewCaseRepository.save(rc);
        log.info("Analyst {} released review case {}", analystId, caseId);
        return ReviewCaseResponse.from(rc, parseJson(rc.getSnapshotJson()));
    }

    /**
     * Records an immutable analyst decision (APPROVE or REJECT), enforces four-eyes separation,
     * writes the HTTP command to {@code review_outcome_outbox}, and emits {@code risk.case.decided}
     * to {@code risk.outbox} all within one atomic DB transaction.
     */
    @Transactional
    public ReviewCaseResponse submitDecision(UUID caseId, UUID analystId, CaseDecisionRequest request) {
        ReviewCase rc = reviewCaseRepository.findByIdForUpdate(caseId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Review case not found: " + caseId));

        // Defensive four-eyes check
        if (analystId.equals(rc.getSenderId()) || analystId.equals(rc.getReceiverId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN,
                    "Four-eyes policy violated: analyst cannot decide their own transfer");
        }

        if (rc.getStatus() == ReviewCaseStatus.CLAIMED && !analystId.equals(rc.getClaimedBy())) {
            throw new BusinessException(ErrorCode.CASE_ALREADY_CLAIMED,
                    "Review case is currently claimed by another analyst");
        }
        if (rc.getStatus() != ReviewCaseStatus.OPEN && rc.getStatus() != ReviewCaseStatus.CLAIMED) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Review case decision is immutable and cannot be changed from status: " + rc.getStatus());
        }
        if (Instant.now().isAfter(rc.getDeadline())) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Review case has passed its deadline and is awaiting expiry");
        }

        ReviewResolution resolution = ReviewResolution.valueOf(request.decision().trim().toUpperCase());
        ReviewCaseStatus targetStatus = (resolution == ReviewResolution.APPROVE)
                ? ReviewCaseStatus.APPROVED
                : ReviewCaseStatus.REJECTED;
        Instant now = Instant.now();

        rc.setStatus(targetStatus);
        rc.setResolution(resolution);
        rc.setResolutionReason(request.reason().trim());
        rc.setResolvedBy(analystId);
        rc.setResolvedAt(now);
        rc.setClaimedBy(null);
        rc.setClaimedAt(null);
        rc = reviewCaseRepository.save(rc);

        // Reliable HTTP command outbox row delivered to transaction-service /internal/transfers/{id}/review-outcome
        reviewOutcomeOutboxRepository.save(new ReviewOutcomeOutbox(
                UUID.randomUUID(),
                rc.getTransferId(),
                rc.getId(),
                resolution,
                CorrelationContext.getCorrelationId()
        ));

        // Domain event outbox row for Notification & Audit
        outboxService.enqueue(new EventEnvelope<>(
                UUID.randomUUID(),
                "risk.case.decided",
                now,
                CorrelationContext.getCorrelationId(),
                new EventEnvelope.Actor(analystId, "ANALYST"),
                new EventEnvelope.Resource("REVIEW_CASE", rc.getId()),
                new RiskEvents.ReviewDecisionMadeEvent(
                        rc.getId(),
                        rc.getTransferId(),
                        rc.getSenderId(),
                        rc.getReceiverId(),
                        analystId,
                        resolution.name(),
                        rc.getResolutionReason(),
                        now
                )
        ));

        if (riskMetrics != null) {
            riskMetrics.recordReviewDecision(resolution);
        }
        refreshOpenQueueMetrics();

        log.info("Analyst {} decided review case {} (transfer {}): {}",
                analystId, caseId, rc.getTransferId(), resolution);
        return ReviewCaseResponse.from(rc, parseJson(rc.getSnapshotJson()));
    }

    @Transactional(readOnly = true)
    public Page<ReviewCaseResponse> getAnalystHistory(UUID analystId, Pageable pageable) {
        // Omit snapshot evidence from history listing so full proof is accessible ONLY via audited GET /risk/cases/{id}
        return reviewCaseRepository.findByResolvedByOrderByResolvedAtDesc(analystId, pageable)
                .map(rc -> ReviewCaseResponse.from(rc, null));
    }

    @Transactional(readOnly = true)
    public RiskStatsResponse getStats() {
        long total = decisionRepository.count();
        long approved = decisionRepository.countByDecision(RiskDecisionType.APPROVED);
        long rejected = decisionRepository.countByDecision(RiskDecisionType.REJECTED);
        long pendingReview = decisionRepository.countByDecision(RiskDecisionType.PENDING_REVIEW);
        long scored = decisionRepository.countByScoredTrue();
        long degraded = decisionRepository.countByDegradedTrue();
        long uncertain = decisionRepository.countByReasonCode(DecisionReasonCode.MODEL_UNCERTAIN);

        double reviewRate = total > 0 ? (double) pendingReview / total : 0.0;
        double degradedRate = total > 0 ? (double) degraded / total : 0.0;
        double uncertaintyRate = scored > 0 ? (double) uncertain / scored : 0.0;

        long openCases = reviewCaseRepository.countByStatusIn(ACTIVE_STATUSES);
        long oldestAge = reviewCaseRepository.findOldestCreatedAtByStatusIn(ACTIVE_STATUSES)
                .map(oldest -> Math.max(0L, Duration.between(oldest, Instant.now()).getSeconds()))
                .orElse(0L);

        Map<String, Long> countsByReason = new LinkedHashMap<>();
        for (DecisionReasonCode code : DecisionReasonCode.values()) {
            countsByReason.put(code.name(), decisionRepository.countByReasonCode(code));
        }

        return new RiskStatsResponse(
                total, approved, rejected, pendingReview, scored, degraded,
                reviewRate, degradedRate, uncertaintyRate,
                openCases, oldestAge, mlServingClient.getCircuitBreakerState(), countsByReason
        );
    }

    public void refreshOpenQueueMetrics() {
        if (riskMetrics == null) {
            return;
        }
        long high = reviewCaseRepository.countByStatusInAndPriorityGreaterThanEqual(ACTIVE_STATUSES, 800);
        long medium = reviewCaseRepository.countByStatusInAndPriorityBetween(ACTIVE_STATUSES, 500, 799);
        long low = reviewCaseRepository.countByStatusInAndPriorityLessThan(ACTIVE_STATUSES, 500);
        long oldestAge = reviewCaseRepository.findOldestCreatedAtByStatusIn(ACTIVE_STATUSES)
                .map(oldest -> Math.max(0L, Duration.between(oldest, Instant.now()).getSeconds()))
                .orElse(0L);
        riskMetrics.updateOpenQueueGauges(high, medium, low, oldestAge);
    }

    private JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            return objectMapper.readTree(raw);
        } catch (Exception ex) {
            return objectMapper.createObjectNode();
        }
    }
}
