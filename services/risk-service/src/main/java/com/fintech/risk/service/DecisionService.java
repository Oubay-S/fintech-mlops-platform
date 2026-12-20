package com.fintech.risk.service;

import com.fintech.risk.domain.Decision;
import com.fintech.risk.domain.RiskDecisionType;
import com.fintech.risk.dto.DecisionRequest;
import com.fintech.risk.dto.DecisionResponse;
import com.fintech.risk.dto.MlPredictResponse;
import com.fintech.risk.metrics.RiskMetrics;
import com.fintech.risk.repository.DecisionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * Orchestrates the idempotent fraud decision pipeline (Conception Plan V2.3 §11.6 & §11.7)
 * with zero database transactions open during ML Serving or evidence enrichment HTTP calls.
 */
@Service
public class DecisionService {

    private static final Logger log = LoggerFactory.getLogger(DecisionService.class);

    private final DecisionRepository decisionRepository;
    private final MlServingClient mlServingClient;
    private final EvidenceEnrichmentClient enrichmentClient;
    private final DecisionTxService decisionTxService;
    private final RiskMetrics riskMetrics;

    @Value("${app.risk.policy.review-balance-ratio:}")
    private String reviewBalanceRatioRaw;

    public DecisionService(DecisionRepository decisionRepository,
                           MlServingClient mlServingClient,
                           EvidenceEnrichmentClient enrichmentClient,
                           DecisionTxService decisionTxService,
                           RiskMetrics riskMetrics) {
        this.decisionRepository = decisionRepository;
        this.mlServingClient = mlServingClient;
        this.enrichmentClient = enrichmentClient;
        this.decisionTxService = decisionTxService;
        this.riskMetrics = riskMetrics;
    }

    @Autowired
    public DecisionService(DecisionRepository decisionRepository,
                           MlServingClient mlServingClient,
                           EvidenceEnrichmentClient enrichmentClient,
                           DecisionTxService decisionTxService,
                           ObjectProvider<RiskMetrics> riskMetricsProvider) {
        this(decisionRepository, mlServingClient, enrichmentClient, decisionTxService,
                riskMetricsProvider != null ? riskMetricsProvider.getIfAvailable() : null);
    }

    public DecisionResponse evaluate(DecisionRequest request) {
        // 1. Idempotency check per transferId (never calls ML again for an already decided transfer)
        Optional<Decision> existing = decisionRepository.findBySubjectId(request.transferId());
        if (existing.isPresent()) {
            log.info("Returning cached idempotent decision {} for transfer {}",
                    existing.get().getId(), request.transferId());
            return DecisionResponse.from(existing.get());
        }

        BigDecimal reviewBalanceRatio = parseOptionalThreshold(reviewBalanceRatioRaw);
        BigDecimal balanceRatio = DecisionPolicyEvaluator.computeBalanceRatio(
                request.amount(), request.senderOldBalance()
        );

        // 2. Pre-ML rules (R1 and R1b) — no ML call when matched
        DecisionPolicyEvaluator.PolicyResult policyResult =
                DecisionPolicyEvaluator.evaluatePreMl(request, reviewBalanceRatio);
        MlPredictResponse mlResponse = null;

        // 3. Call ML Serving outside any DB transaction and apply R2–R6
        if (policyResult == null) {
            try {
                mlResponse = mlServingClient.predict(request);
                policyResult = DecisionPolicyEvaluator.evaluatePostMl(
                        mlResponse,
                        request.amount(),
                        request.senderOldBalance(),
                        balanceRatio,
                        reviewBalanceRatio
                );
            } catch (Exception ex) {
                policyResult = DecisionPolicyEvaluator.degradedFallback(balanceRatio);
            }
        }

        // 4. Build lightweight base snapshot with ZERO synchronous HTTP calls so POST /internal/decisions
        // stays strictly within the §17.4 latency budget. Party profiles/activity are enriched lazily on first view.
        EvidenceEnrichmentClient.SnapshotResult snapshot = null;
        if (policyResult.decision() == RiskDecisionType.PENDING_REVIEW) {
            snapshot = enrichmentClient.buildBaseSnapshot(
                    request.transferId(),
                    request.senderId(),
                    request.receiverId(),
                    request.amount(),
                    request.type().trim().toUpperCase(),
                    policyResult.balanceRatio(),
                    policyResult,
                    mlResponse
            );
        }

        // 5. Persist decision + optional review case + outbox events atomically
        try {
            Decision saved = decisionTxService.persistDecisionAndOptionalCase(
                    request, policyResult, mlResponse, snapshot
            );
            if (riskMetrics != null) {
                riskMetrics.recordDecision(
                        saved.getDecision(), saved.getReasonCode(), saved.isDegraded(), saved.isScored()
                );
            }
            log.info("Evaluated transfer {}: rule={}, decision={}, reason={}, degraded={}, scored={}",
                    request.transferId(), policyResult.matchedRule(), saved.getDecision(),
                    saved.getReasonCode(), saved.isDegraded(), saved.isScored());
            return DecisionResponse.from(saved);
        } catch (DataIntegrityViolationException raceEx) {
            log.info("Concurrent evaluation raced on transfer {}; returning persisted decision", request.transferId());
            return decisionRepository.findBySubjectId(request.transferId())
                    .map(DecisionResponse::from)
                    .orElseThrow(() -> raceEx);
        }
    }

    static BigDecimal parseOptionalThreshold(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            BigDecimal parsed = new BigDecimal(raw.trim());
            return parsed.compareTo(BigDecimal.ZERO) > 0 ? parsed : null;
        } catch (NumberFormatException ex) {
            log.warn("Invalid app.risk.policy.review-balance-ratio value '{}'; rule R5 disabled", raw);
            return null;
        }
    }
}
