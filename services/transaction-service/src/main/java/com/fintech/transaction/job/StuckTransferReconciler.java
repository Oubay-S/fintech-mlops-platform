package com.fintech.transaction.job;

import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.dto.DecisionRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.repository.WalletRepository;
import com.fintech.transaction.service.RiskClient;
import com.fintech.transaction.service.TransferService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

@Component
public class StuckTransferReconciler {

    private static final Logger log = LoggerFactory.getLogger(StuckTransferReconciler.class);

    private final StuckTransferClaimService claimService;
    private final WalletRepository walletRepository;
    private final RiskClient riskClient;
    private final TransferService transferService;

    @Value("${app.reconciler.stuck-after-seconds:120}")
    private long stuckAfterSeconds;

    @Value("${app.reconciler.pending-review-retry-seconds:120}")
    private long pendingReviewRetrySeconds;

    public StuckTransferReconciler(StuckTransferClaimService claimService,
                                   WalletRepository walletRepository,
                                   RiskClient riskClient,
                                   TransferService transferService) {
        this.claimService = claimService;
        this.walletRepository = walletRepository;
        this.riskClient = riskClient;
        this.transferService = transferService;
    }

    @Scheduled(fixedDelayString = "${app.reconciler.interval-ms:30000}")
    public void reconcileStuckTransfers() {
        Instant processingThreshold = Instant.now().minus(stuckAfterSeconds, ChronoUnit.SECONDS);
        List<Transfer> stuckTransfers = claimService.claimStuckTransfers(processingThreshold, 50);

        if (!stuckTransfers.isEmpty()) {
            log.info("Found {} stuck transfer(s) in PROCESSING state older than {}s. Reconciling...",
                    stuckTransfers.size(), stuckAfterSeconds);
            for (Transfer transfer : stuckTransfers) {
                reconcileSingle(transfer, false);
            }
        }

        // Also re-submit degraded PENDING_REVIEW transfers in case Risk decided APPROVED/REJECTED after caller timeout
        // or never received the original request (preventing indefinite holds without a review case).
        Instant pendingThreshold = Instant.now().minus(pendingReviewRetrySeconds, ChronoUnit.SECONDS);
        List<Transfer> stuckPending = claimService.claimStuckDegradedPendingReviews(pendingThreshold, 50);
        if (!stuckPending.isEmpty()) {
            log.info("Found {} degraded PENDING_REVIEW transfer(s) older than {}s. Reconciling with risk-service...",
                    stuckPending.size(), pendingReviewRetrySeconds);
            for (Transfer transfer : stuckPending) {
                reconcileSingle(transfer, true);
            }
        }
    }

    private void reconcileSingle(Transfer transfer, boolean alreadyPendingReview) {
        try {
            var senderWalletOpt = walletRepository.findByUserId(transfer.getSenderId());
            var receiverWalletOpt = walletRepository.findByUserId(transfer.getReceiverId());
            // Prefer pre-hold balance snapshots captured in Tx1 so concurrent transfers never skew ML features/R5 ratio.
            // Falls back to current wallet balance only for legacy rows created before V3 migration.
            BigDecimal senderBal = transfer.getSenderOldBalance() != null
                    ? transfer.getSenderOldBalance()
                    : senderWalletOpt.map(w -> w.getBalance()).orElse(BigDecimal.ZERO);
            BigDecimal receiverBal = transfer.getReceiverOldBalance() != null
                    ? transfer.getReceiverOldBalance()
                    : receiverWalletOpt.map(w -> w.getBalance()).orElse(BigDecimal.ZERO);
            String senderStatus = senderWalletOpt.map(w -> w.getOwnerStatus() != null ? w.getOwnerStatus().name() : null).orElse(null);
            String receiverStatus = receiverWalletOpt.map(w -> w.getOwnerStatus() != null ? w.getOwnerStatus().name() : null).orElse(null);

            DecisionRequest request = new DecisionRequest(
                    transfer.getId(),
                    transfer.getSenderId(),
                    transfer.getReceiverId(),
                    transfer.getAmount(),
                    transfer.getType().name(),
                    senderBal,
                    senderBal.subtract(transfer.getAmount()),
                    receiverBal,
                    receiverBal.add(transfer.getAmount()),
                    senderStatus,
                    receiverStatus
            );

            DecisionResponse decision = riskClient.evaluateTransfer(request);
            // Once Risk persists a degraded PENDING_REVIEW decision + review_cases row, its lifecycle is resolved
            // by analyst action or ReviewCaseExpiryJob (REJECT_EXPIRED) via /review-outcome, not by re-running ML.
            // Skip duplicate review_queued events while Risk still returns that cached degraded decision.
            if (alreadyPendingReview
                    && "PENDING_REVIEW".equalsIgnoreCase(decision.decision())
                    && decision.degraded()) {
                log.debug("Degraded PENDING_REVIEW transfer {} still awaiting analyst resolution or expiry", transfer.getId());
                return;
            }
            transferService.executeTx2(transfer.getId(), decision);
            log.info("Successfully reconciled transfer {} (decision={})", transfer.getId(), decision.decision());
        } catch (Exception e) {
            log.error("Failed to reconcile transfer {}: {}", transfer.getId(), e.getMessage());
        }
    }
}
