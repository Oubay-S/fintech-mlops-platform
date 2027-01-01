package com.fintech.transaction.service;

import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.outbox.EventEnvelope;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.transaction.domain.AccountKind;
import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.domain.IdempotencyKeyId;
import com.fintech.transaction.domain.LedgerEntry;
import com.fintech.transaction.domain.LedgerEntryType;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.domain.RejectionReason;
import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.domain.TransferStatus;
import com.fintech.transaction.domain.TransferType;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.dto.CreateTransferRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.dto.ReviewOutcomeRequest;
import com.fintech.transaction.dto.TransferCompletedEvent;
import com.fintech.transaction.dto.TransferRejectedEvent;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.dto.TransferSentToReviewEvent;
import com.fintech.transaction.metrics.TransactionMetrics;
import com.fintech.transaction.repository.IdempotencyRecordRepository;
import com.fintech.transaction.repository.LedgerEntryRepository;
import com.fintech.transaction.repository.PaymentRequestRepository;
import com.fintech.transaction.repository.TransferRepository;
import com.fintech.transaction.repository.WalletRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Executes short, atomic database transaction phases (Tx1 and Tx2) for transfers
 * via a separate Spring bean so @Transactional(REQUIRES_NEW) proxy boundaries and
 * SELECT ... FOR UPDATE row locks are strictly enforced.
 */
@Service
public class TransferTxService {

    private static final Logger log = LoggerFactory.getLogger(TransferTxService.class);

    private final TransferRepository transferRepository;
    private final WalletRepository walletRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final PaymentRequestRepository paymentRequestRepository;
    private final WalletService walletService;
    private final OutboxService outboxService;
    private final IdempotencyRecordRepository idempotencyRecordRepository;
    private final TransactionMetrics metrics;

    public TransferTxService(TransferRepository transferRepository,
                             WalletRepository walletRepository,
                             LedgerEntryRepository ledgerEntryRepository,
                             PaymentRequestRepository paymentRequestRepository,
                             WalletService walletService,
                             OutboxService outboxService) {
        this.transferRepository = transferRepository;
        this.walletRepository = walletRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.paymentRequestRepository = paymentRequestRepository;
        this.walletService = walletService;
        this.outboxService = outboxService;
        this.idempotencyRecordRepository = null;
        this.metrics = null;
    }

    @Autowired
    public TransferTxService(TransferRepository transferRepository,
                             WalletRepository walletRepository,
                             LedgerEntryRepository ledgerEntryRepository,
                             PaymentRequestRepository paymentRequestRepository,
                             WalletService walletService,
                             OutboxService outboxService,
                             ObjectProvider<IdempotencyRecordRepository> idempotencyRecordRepositoryProvider,
                             ObjectProvider<TransactionMetrics> metricsProvider) {
        this.transferRepository = transferRepository;
        this.walletRepository = walletRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.paymentRequestRepository = paymentRequestRepository;
        this.walletService = walletService;
        this.outboxService = outboxService;
        this.idempotencyRecordRepository = idempotencyRecordRepositoryProvider != null
                ? idempotencyRecordRepositoryProvider.getIfAvailable() : null;
        this.metrics = metricsProvider != null ? metricsProvider.getIfAvailable() : null;
    }

    public record Tx1Result(UUID transferId, UUID senderWalletId, UUID receiverWalletId,
                            BigDecimal senderOldBalance, BigDecimal receiverOldBalance,
                            String senderStatus, String receiverStatus) {
        public Tx1Result(UUID transferId, UUID senderWalletId, UUID receiverWalletId,
                         BigDecimal senderOldBalance, BigDecimal receiverOldBalance) {
            this(transferId, senderWalletId, receiverWalletId, senderOldBalance, receiverOldBalance, null, null);
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Tx1Result executeTx1(UUID senderId, CreateTransferRequest request, UUID paymentRequestId) {
        return executeTx1(senderId, request, paymentRequestId, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Tx1Result executeTx1(UUID senderId,
                                CreateTransferRequest request,
                                UUID paymentRequestId,
                                IdempotencyKeyId idempotencyKeyId) {
        // Resolve wallet IDs as scalars only so unlocked Wallet entities are never cached in Hibernate L1
        // before SELECT ... FOR UPDATE runs inside lockWalletsInAscendingOrder.
        UUID senderWalletId = walletRepository.findIdByUserId(senderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PROVISIONING, "Sender wallet is being provisioned"));
        UUID receiverWalletId = walletRepository.findIdByUserId(request.receiverId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RECEIVER_NOT_FOUND, "Receiver wallet not found"));

        // Lock both wallets in ascending UUID order before mutating or performing final state checks
        WalletService.LockedWallets locked = walletService.lockWalletsInAscendingOrder(senderWalletId, receiverWalletId);
        Wallet lockedSender = locked.walletA().getId().equals(senderWalletId) ? locked.walletA() : locked.walletB();
        Wallet lockedReceiver = locked.walletA().getId().equals(receiverWalletId) ? locked.walletA() : locked.walletB();

        if (lockedSender.getOwnerStatus() != AccountStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.ACCOUNT_RESTRICTED, "Sender account is restricted or suspended");
        }
        if (lockedReceiver.getOwnerStatus() != AccountStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.ACCOUNT_RESTRICTED, "Receiver account is restricted or suspended");
        }

        if (request.type() == TransferType.CASH_OUT && lockedReceiver.getOwnerKind() != AccountKind.AGENT) {
            throw new BusinessException(ErrorCode.INVALID_RECEIVER_KIND, "CASH_OUT requires a cash agent receiver");
        }
        if (request.type() == TransferType.TRANSFER && lockedReceiver.getOwnerKind() == AccountKind.AGENT) {
            throw new BusinessException(ErrorCode.INVALID_RECEIVER_KIND, "P2P transfer receiver cannot be an agent");
        }

        BigDecimal available = lockedSender.getAvailableBalance();
        if (available.compareTo(request.amount()) < 0) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_FUNDS,
                    "Available balance (" + available + ") is lower than requested amount (" + request.amount() + ")");
        }

        BigDecimal senderOldBalance = lockedSender.getBalance();
        BigDecimal receiverOldBalance = lockedReceiver.getBalance();

        // Place hold on sender wallet
        lockedSender.setHeldAmount(lockedSender.getHeldAmount().add(request.amount()));
        walletRepository.save(lockedSender);

        // Create transfer in PROCESSING state
        Transfer transfer = new Transfer(
                UUID.randomUUID(),
                senderId,
                request.receiverId(),
                request.amount(),
                request.type(),
                TransferStatus.PROCESSING
        );
        transfer.setPaymentRequestId(paymentRequestId);
        transfer.setSenderOldBalance(senderOldBalance);
        transfer.setReceiverOldBalance(receiverOldBalance);
        transfer = transferRepository.save(transfer);

        // Link idempotency record to the committed transfer inside Tx1 for safe crash recovery
        if (idempotencyKeyId != null && idempotencyRecordRepository != null) {
            final UUID committedTransferId = transfer.getId();
            idempotencyRecordRepository.findById(idempotencyKeyId).ifPresent(record -> {
                record.setTransferId(committedTransferId);
                idempotencyRecordRepository.save(record);
            });
        }

        // Record HOLD ledger entry
        LedgerEntry holdEntry = new LedgerEntry(
                UUID.randomUUID(),
                lockedSender,
                transfer.getId(),
                LedgerEntryType.HOLD,
                request.amount(),
                lockedSender.getBalance(),
                lockedSender.getHeldAmount()
        );
        ledgerEntryRepository.save(holdEntry);

        recordTransferStatus(TransferStatus.PROCESSING, null);
        log.info("Tx1 completed for transfer {}: held {} on wallet {}", transfer.getId(), request.amount(), lockedSender.getId());
        return new Tx1Result(
                transfer.getId(),
                lockedSender.getId(),
                lockedReceiver.getId(),
                senderOldBalance,
                receiverOldBalance,
                lockedSender.getOwnerStatus() != null ? lockedSender.getOwnerStatus().name() : null,
                lockedReceiver.getOwnerStatus() != null ? lockedReceiver.getOwnerStatus().name() : null
        );
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TransferResponse executeTx2(UUID transferId, DecisionResponse decision) {
        Transfer transfer = transferRepository.findByIdForUpdate(transferId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Transfer not found: " + transferId));

        if (transfer.getStatus() == TransferStatus.COMPLETED || transfer.getStatus() == TransferStatus.REJECTED) {
            log.info("Transfer {} already finalized with status {}, returning existing state", transferId, transfer.getStatus());
            return TransferResponse.from(transfer);
        }

        return applyDecisionInternal(transfer, decision);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TransferResponse applyReviewOutcome(UUID transferId, ReviewOutcomeRequest request) {
        Transfer transfer = transferRepository.findByIdForUpdate(transferId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Transfer not found: " + transferId));

        if (transfer.getStatus() != TransferStatus.PENDING_REVIEW) {
            log.info("Transfer {} is not in PENDING_REVIEW (status={}), skipping review outcome", transferId, transfer.getStatus());
            return TransferResponse.from(transfer);
        }

        DecisionResponse syntheticDecision;
        String outcome = request.outcome() != null ? request.outcome().toUpperCase() : "";
        switch (outcome) {
            case "APPROVE" -> syntheticDecision = new DecisionResponse("APPROVED", null, false, request.caseId());
            case "REJECT_EXPIRED" -> syntheticDecision = new DecisionResponse("REJECTED", "REVIEW_EXPIRED", false, request.caseId());
            case "REJECT" -> syntheticDecision = new DecisionResponse("REJECTED", "ANALYST_DECISION", false, request.caseId());
            default -> throw new BusinessException(
                    ErrorCode.VALIDATION_FAILED,
                    "Unsupported review outcome: " + request.outcome()
            );
        }

        return applyDecisionInternal(transfer, syntheticDecision);
    }

    private TransferResponse applyDecisionInternal(Transfer transfer, DecisionResponse decision) {
        // Resolve wallet IDs as scalars only so unlocked Wallet entities are never cached in Hibernate L1
        // before SELECT ... FOR UPDATE runs inside lockWalletsInAscendingOrder.
        UUID senderWalletId = walletRepository.findIdByUserId(transfer.getSenderId()).orElseThrow();
        UUID receiverWalletId = walletRepository.findIdByUserId(transfer.getReceiverId()).orElseThrow();

        // Lock wallets in ascending UUID order
        WalletService.LockedWallets locked = walletService.lockWalletsInAscendingOrder(senderWalletId, receiverWalletId);
        Wallet lockedSender = locked.walletA().getId().equals(senderWalletId) ? locked.walletA() : locked.walletB();
        Wallet lockedReceiver = locked.walletA().getId().equals(receiverWalletId) ? locked.walletA() : locked.walletB();

        String decisionType = decision != null && decision.decision() != null ? decision.decision().toUpperCase() : "PENDING_REVIEW";
        UUID decisionId = decision != null ? decision.decisionId() : UUID.randomUUID();

        switch (decisionType) {
            case "APPROVED" -> {
                // Step 1: release hold first so RELEASE entry records the accurate pre-debit balance_after
                lockedSender.setHeldAmount(lockedSender.getHeldAmount().subtract(transfer.getAmount()));
                ledgerEntryRepository.save(new LedgerEntry(
                        UUID.randomUUID(), lockedSender, transfer.getId(),
                        LedgerEntryType.RELEASE, transfer.getAmount(), lockedSender.getBalance(), lockedSender.getHeldAmount()
                ));

                // Step 2: debit sender balance and persist both updates
                lockedSender.setBalance(lockedSender.getBalance().subtract(transfer.getAmount()));
                walletRepository.save(lockedSender);

                ledgerEntryRepository.save(new LedgerEntry(
                        UUID.randomUUID(), lockedSender, transfer.getId(),
                        LedgerEntryType.DEBIT, transfer.getAmount(), lockedSender.getBalance(), lockedSender.getHeldAmount()
                ));

                lockedReceiver.setBalance(lockedReceiver.getBalance().add(transfer.getAmount()));
                walletRepository.save(lockedReceiver);

                ledgerEntryRepository.save(new LedgerEntry(
                        UUID.randomUUID(), lockedReceiver, transfer.getId(),
                        LedgerEntryType.CREDIT, transfer.getAmount(), lockedReceiver.getBalance(), lockedReceiver.getHeldAmount()
                ));

                transfer.setStatus(TransferStatus.COMPLETED);
                transfer.setDecisionId(decisionId);
                transferRepository.save(transfer);
                syncLinkedPaymentRequest(transfer.getPaymentRequestId(), PaymentRequestStatus.COMPLETED);

                outboxService.enqueue(new EventEnvelope<>(
                        UUID.randomUUID(),
                        "transaction.transfer.completed",
                        Instant.now(),
                        CorrelationContext.getCorrelationId(),
                        new EventEnvelope.Actor(transfer.getSenderId(), "CUSTOMER"),
                        new EventEnvelope.Resource("TRANSFER", transfer.getId()),
                        new TransferCompletedEvent(transfer.getId(), transfer.getSenderId(), transfer.getReceiverId(),
                                transfer.getAmount(), transfer.getType().name(), Instant.now())
                ));
                recordTransferStatus(TransferStatus.COMPLETED, null);
                log.info("Transfer {} COMPLETED successfully", transfer.getId());
            }
            case "REJECTED" -> {
                lockedSender.setHeldAmount(lockedSender.getHeldAmount().subtract(transfer.getAmount()));
                walletRepository.save(lockedSender);

                ledgerEntryRepository.save(new LedgerEntry(
                        UUID.randomUUID(), lockedSender, transfer.getId(),
                        LedgerEntryType.RELEASE, transfer.getAmount(), lockedSender.getBalance(), lockedSender.getHeldAmount()
                ));

                transfer.setStatus(TransferStatus.REJECTED);
                transfer.setDecisionId(decisionId);
                transfer.setRejectionReason(mapReason(decision != null ? decision.reasonCode() : null));
                transferRepository.save(transfer);
                syncLinkedPaymentRequest(transfer.getPaymentRequestId(), PaymentRequestStatus.REJECTED);

                String rejectionReason = transfer.getRejectionReason() != null ? transfer.getRejectionReason().name() : "RISK_POLICY";
                outboxService.enqueue(new EventEnvelope<>(
                        UUID.randomUUID(),
                        "transaction.transfer.rejected",
                        Instant.now(),
                        CorrelationContext.getCorrelationId(),
                        new EventEnvelope.Actor(transfer.getSenderId(), "CUSTOMER"),
                        new EventEnvelope.Resource("TRANSFER", transfer.getId()),
                        new TransferRejectedEvent(transfer.getId(), transfer.getSenderId(), transfer.getReceiverId(),
                                transfer.getAmount(), transfer.getType().name(),
                                rejectionReason,
                                Instant.now())
                ));
                recordTransferStatus(TransferStatus.REJECTED, rejectionReason);
                log.info("Transfer {} REJECTED with reason {}", transfer.getId(), transfer.getRejectionReason());
            }
            default -> {
                boolean unknownDecision = !"PENDING_REVIEW".equals(decisionType);
                if (unknownDecision) {
                    log.warn("Transfer {} received unrecognized Risk decision '{}'; falling back to PENDING_REVIEW (degraded=true)",
                            transfer.getId(), decisionType);
                }
                transfer.setStatus(TransferStatus.PENDING_REVIEW);
                transfer.setDecisionId(decisionId);
                transfer.setDegraded((decision != null && decision.degraded()) || unknownDecision);
                transferRepository.save(transfer);

                outboxService.enqueue(new EventEnvelope<>(
                        UUID.randomUUID(),
                        "transaction.transfer.review_queued",
                        Instant.now(),
                        CorrelationContext.getCorrelationId(),
                        new EventEnvelope.Actor(transfer.getSenderId(), "CUSTOMER"),
                        new EventEnvelope.Resource("TRANSFER", transfer.getId()),
                        new TransferSentToReviewEvent(transfer.getId(), transfer.getSenderId(), transfer.getReceiverId(),
                                transfer.getAmount(), transfer.getType().name(), decisionId, transfer.isDegraded(), Instant.now())
                ));
                String reviewReason = unknownDecision
                        ? "UNKNOWN_DECISION"
                        : (transfer.isDegraded() ? "SERVICE_DEGRADED" : (decision != null ? decision.reasonCode() : null));
                recordTransferStatus(TransferStatus.PENDING_REVIEW, reviewReason);
                log.info("Transfer {} moved to PENDING_REVIEW (degraded={})", transfer.getId(), transfer.isDegraded());
            }
        }

        return TransferResponse.from(transfer);
    }

    private void syncLinkedPaymentRequest(UUID paymentRequestId, PaymentRequestStatus targetStatus) {
        if (paymentRequestId == null) {
            return;
        }
        paymentRequestRepository.findByIdForUpdate(paymentRequestId).ifPresent(pr -> {
            PaymentRequestStatus previous = pr.getStatus();
            pr.setStatus(targetStatus);
            paymentRequestRepository.save(pr);
            if (previous != targetStatus && metrics != null) {
                metrics.recordPaymentRequestTransition(targetStatus);
            }
            log.info("Synced linked payment request {} status to {}", paymentRequestId, targetStatus);
        });
    }

    private void recordTransferStatus(TransferStatus status, String reason) {
        if (metrics != null) {
            metrics.recordTransferTransition(status, reason);
        }
    }

    private RejectionReason mapReason(String reasonCode) {
        if (reasonCode == null) return RejectionReason.RISK_POLICY;
        try {
            return RejectionReason.valueOf(reasonCode.toUpperCase());
        } catch (IllegalArgumentException e) {
            return RejectionReason.RISK_POLICY;
        }
    }
}
