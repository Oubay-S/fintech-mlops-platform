package com.fintech.transaction.service;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.transaction.domain.IdempotencyKeyId;
import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.domain.TransferStatus;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.dto.ActivitySummaryResponse;
import com.fintech.transaction.dto.CreateTransferRequest;
import com.fintech.transaction.dto.DecisionRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.dto.ReviewOutcomeRequest;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.repository.TransferRepository;
import com.fintech.transaction.repository.WalletRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class TransferService {

    private final TransferRepository transferRepository;
    private final WalletRepository walletRepository;
    private final TransferTxService transferTxService;
    private final RiskClient riskClient;

    @Value("${app.transfer.max-amount:10000000.00}")
    private BigDecimal maxTransferAmount;

    public TransferService(TransferRepository transferRepository,
                           WalletRepository walletRepository,
                           TransferTxService transferTxService,
                           RiskClient riskClient) {
        this.transferRepository = transferRepository;
        this.walletRepository = walletRepository;
        this.transferTxService = transferTxService;
        this.riskClient = riskClient;
    }

    /**
     * Executes 2-phase transfer workflow with zero open DB connection during Risk HTTP call:
     * Tx1: Validate, lock wallets ascending, place HOLD, save transfer PROCESSING.
     * Outside Tx: Call Risk service for real-time scoring.
     * Tx2: Apply decision (RELEASE+DEBIT+CREDIT or RELEASE+REJECT or KEEP_HOLD).
     */
    public TransferResponse createTransfer(UUID senderId, CreateTransferRequest request) {
        return createTransferInternal(senderId, request, null, null);
    }

    public TransferResponse createTransfer(UUID senderId, CreateTransferRequest request, IdempotencyKeyId idempotencyKeyId) {
        return createTransferInternal(senderId, request, null, idempotencyKeyId);
    }

    public TransferResponse createTransferInternal(UUID senderId, CreateTransferRequest request, UUID paymentRequestId) {
        return createTransferInternal(senderId, request, paymentRequestId, null);
    }

    public TransferResponse createTransferInternal(UUID senderId,
                                                   CreateTransferRequest request,
                                                   UUID paymentRequestId,
                                                   IdempotencyKeyId idempotencyKeyId) {
        validateTransferRequest(senderId, request);

        // Phase 1: Tx1 - Funds check and hold (commits immediately via TransferTxService)
        TransferTxService.Tx1Result tx1Result = transferTxService.executeTx1(senderId, request, paymentRequestId, idempotencyKeyId);

        // Call Risk service outside any DB transaction (including owner statuses for Rule R1)
        DecisionRequest decisionRequest = new DecisionRequest(
                tx1Result.transferId(),
                senderId,
                request.receiverId(),
                request.amount(),
                request.type().name(),
                tx1Result.senderOldBalance(),
                tx1Result.senderOldBalance().subtract(request.amount()),
                tx1Result.receiverOldBalance(),
                tx1Result.receiverOldBalance().add(request.amount()),
                tx1Result.senderStatus(),
                tx1Result.receiverStatus()
        );
        DecisionResponse decision = riskClient.evaluateTransfer(decisionRequest);

        // Phase 2: Tx2 - Apply decision (commits immediately via TransferTxService)
        return transferTxService.executeTx2(tx1Result.transferId(), decision);
    }

    @Transactional(readOnly = true)
    public Optional<IdempotencyService.RecoveredTransfer<TransferResponse>> lookupTransferForIdempotencyRecovery(UUID transferId) {
        return transferRepository.findById(transferId)
                .map(transfer -> {
                    boolean finalized = transfer.getStatus() != TransferStatus.PROCESSING;
                    return new IdempotencyService.RecoveredTransfer<>(finalized, TransferResponse.from(transfer));
                });
    }

    public TransferResponse executeTx2(UUID transferId, DecisionResponse decision) {
        return transferTxService.executeTx2(transferId, decision);
    }

    public TransferResponse applyReviewOutcome(UUID transferId, ReviewOutcomeRequest request) {
        return transferTxService.applyReviewOutcome(transferId, request);
    }

    private void validateTransferRequest(UUID senderId, CreateTransferRequest request) {
        if (senderId == null || request == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid transfer request");
        }
        if (request.receiverId().equals(senderId)) {
            throw new BusinessException(ErrorCode.RECEIVER_NOT_FOUND, "Self-transfer is not permitted");
        }
        if (request.amount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Transfer amount must be positive");
        }
        if (request.amount().compareTo(maxTransferAmount) > 0) {
            throw new BusinessException(ErrorCode.LIMIT_EXCEEDED, "Amount exceeds max limit of " + maxTransferAmount);
        }
    }

    @Transactional(readOnly = true)
    public Page<TransferResponse> getTransfers(UUID userId, Pageable pageable) {
        return transferRepository.findBySenderIdOrReceiverIdOrderByCreatedAtDesc(userId, pageable)
                .map(TransferResponse::from);
    }

    @Transactional(readOnly = true)
    public TransferResponse getTransfer(UUID transferId, UUID requestingUserId) {
        Transfer transfer = transferRepository.findById(transferId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Transfer not found: " + transferId));

        if (!transfer.getSenderId().equals(requestingUserId) && !transfer.getReceiverId().equals(requestingUserId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Transfer not found or not owned by user");
        }

        return TransferResponse.from(transfer);
    }

    @Transactional(readOnly = true)
    public ActivitySummaryResponse getActivitySummary(UUID userId) {
        Wallet wallet = walletRepository.findByUserId(userId).orElse(null);
        BigDecimal balance = wallet != null ? wallet.getBalance() : BigDecimal.ZERO;
        BigDecimal held = wallet != null ? wallet.getHeldAmount() : BigDecimal.ZERO;

        long totalTransfersCount = transferRepository.countBySenderIdOrReceiverId(userId, userId);
        List<Transfer> recent = transferRepository.findRecentTransfersByUser(userId, PageRequest.of(0, 10));
        List<TransferResponse> responses = recent.stream().map(TransferResponse::from).toList();

        return new ActivitySummaryResponse(userId, balance, held, totalTransfersCount, responses);
    }
}
