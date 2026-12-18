package com.fintech.transaction.service;

import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.outbox.EventEnvelope;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.transaction.domain.AccountKind;
import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.domain.TransferType;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.dto.CreatePaymentRequest;
import com.fintech.transaction.dto.CreateTransferRequest;
import com.fintech.transaction.dto.PaymentRequestCreatedEvent;
import com.fintech.transaction.dto.PaymentRequestExpiredEvent;
import com.fintech.transaction.dto.PaymentRequestResponse;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.metrics.TransactionMetrics;
import com.fintech.transaction.repository.PaymentRequestRepository;
import com.fintech.transaction.repository.WalletRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

@Service
public class PaymentRequestService {

    private static final Logger log = LoggerFactory.getLogger(PaymentRequestService.class);

    private final PaymentRequestRepository paymentRequestRepository;
    private final WalletRepository walletRepository;
    private final TransferService transferService;
    private final PaymentRequestTxHelper txHelper;
    private final OutboxService outboxService;
    private final TransactionMetrics metrics;

    @Value("${app.request.ttl-seconds:120}")
    private long requestTtlSeconds;

    @Value("${app.request.max-per-minute:5}")
    private long maxRequestsPerMinute;

    @Value("${app.transfer.max-amount:10000000.00}")
    private BigDecimal maxTransferAmount;

    public PaymentRequestService(PaymentRequestRepository paymentRequestRepository,
                                 WalletRepository walletRepository,
                                 TransferService transferService,
                                 PaymentRequestTxHelper txHelper,
                                 OutboxService outboxService) {
        this.paymentRequestRepository = paymentRequestRepository;
        this.walletRepository = walletRepository;
        this.transferService = transferService;
        this.txHelper = txHelper;
        this.outboxService = outboxService;
        this.metrics = null;
    }

    @Autowired
    public PaymentRequestService(PaymentRequestRepository paymentRequestRepository,
                                 WalletRepository walletRepository,
                                 TransferService transferService,
                                 PaymentRequestTxHelper txHelper,
                                 OutboxService outboxService,
                                 ObjectProvider<TransactionMetrics> metricsProvider) {
        this.paymentRequestRepository = paymentRequestRepository;
        this.walletRepository = walletRepository;
        this.transferService = transferService;
        this.txHelper = txHelper;
        this.outboxService = outboxService;
        this.metrics = metricsProvider != null ? metricsProvider.getIfAvailable() : null;
    }

    /**
     * Requester initiates a live payment request.
     * No funds check, no hold, and no scoring at creation time.
     */
    @Transactional
    public PaymentRequestResponse createPaymentRequest(UUID requesterId, CreatePaymentRequest request) {
        if (requesterId == null || request == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Invalid payment request");
        }
        if (requesterId.equals(request.payerId())) {
            throw new BusinessException(ErrorCode.RECEIVER_NOT_FOUND, "Cannot create payment request to oneself");
        }
        if (request.amount().compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Request amount must be positive");
        }
        if (request.amount().compareTo(maxTransferAmount) > 0) {
            throw new BusinessException(ErrorCode.LIMIT_EXCEEDED, "Amount exceeds max limit of " + maxTransferAmount);
        }

        // Serialize concurrent creations per requester by locking the requester wallet before rate-limit count
        Wallet requesterWallet = walletRepository.findByUserIdForUpdate(requesterId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PROVISIONING, "Requester wallet not found"));
        Wallet payerWallet = walletRepository.findByUserId(request.payerId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RECEIVER_NOT_FOUND, "Payer wallet not found"));

        if (requesterWallet.getOwnerKind() == AccountKind.AGENT || payerWallet.getOwnerKind() == AccountKind.AGENT) {
            throw new BusinessException(ErrorCode.INVALID_RECEIVER_KIND, "Cash agents cannot participate in payment requests");
        }

        // Abuse rate-limit: at most N creations per minute per user
        Instant now = Instant.now();
        Instant oneMinuteAgo = now.minus(1, ChronoUnit.MINUTES);
        long recentCount = paymentRequestRepository.countByRequesterIdAndCreatedAtAfter(requesterId, oneMinuteAgo);
        if (recentCount >= maxRequestsPerMinute) {
            throw new BusinessException(ErrorCode.RATE_LIMITED,
                    "Exceeded maximum of " + maxRequestsPerMinute + " payment requests per minute");
        }

        // Only one active PENDING request permitted per (requester, payer) pair.
        // If an existing PENDING row is already past its TTL, expire it immediately so the new request can proceed.
        Optional<PaymentRequest> existingPendingOpt = paymentRequestRepository
                .findByRequesterIdAndPayerIdAndStatus(requesterId, request.payerId(), PaymentRequestStatus.PENDING);
        if (existingPendingOpt.isPresent()) {
            PaymentRequest existingPending = existingPendingOpt.get();
            if (!existingPending.isExpired(now)) {
                throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                        "A pending payment request already exists between requester and payer");
            }
            existingPending.setStatus(PaymentRequestStatus.EXPIRED);
            paymentRequestRepository.saveAndFlush(existingPending);
            outboxService.enqueue(new EventEnvelope<>(
                    UUID.randomUUID(),
                    "transaction.payment_request.expired",
                    now,
                    CorrelationContext.getCorrelationId(),
                    new EventEnvelope.Actor(requesterId, "CUSTOMER"),
                    new EventEnvelope.Resource("PAYMENT_REQUEST", existingPending.getId()),
                    new PaymentRequestExpiredEvent(existingPending.getId(), requesterId, request.payerId(), now)
            ));
            recordStatus(PaymentRequestStatus.EXPIRED);
        } else if (paymentRequestRepository.existsByRequesterIdAndPayerIdAndStatus(
                requesterId, request.payerId(), PaymentRequestStatus.PENDING)) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "A pending payment request already exists between requester and payer");
        }

        Instant expiresAt = now.plus(requestTtlSeconds, ChronoUnit.SECONDS);
        PaymentRequest paymentRequest = new PaymentRequest(
                UUID.randomUUID(),
                requesterId,
                request.payerId(),
                request.amount(),
                request.note(),
                expiresAt
        );
        try {
            paymentRequest = paymentRequestRepository.saveAndFlush(paymentRequest);
        } catch (DataIntegrityViolationException ex) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "A pending payment request already exists between requester and payer");
        }
        recordStatus(PaymentRequestStatus.PENDING);

        // Outbox event
        outboxService.enqueue(new EventEnvelope<>(
                UUID.randomUUID(),
                "transaction.payment_request.created",
                Instant.now(),
                CorrelationContext.getCorrelationId(),
                new EventEnvelope.Actor(requesterId, "CUSTOMER"),
                new EventEnvelope.Resource("PAYMENT_REQUEST", paymentRequest.getId()),
                new PaymentRequestCreatedEvent(paymentRequest.getId(), requesterId, request.payerId(),
                        request.amount(), request.note(), expiresAt, Instant.now())
        ));

        log.info("Created payment request {} from {} to {} for amount {}, expiresAt {}",
                paymentRequest.getId(), requesterId, request.payerId(), request.amount(), expiresAt);

        return PaymentRequestResponse.from(paymentRequest, Instant.now());
    }

    /**
     * Retrieves payment requests for incoming (payer) or outgoing (requester).
     * Server-side filtering in JPQL: expired PENDING rows are excluded before pagination
     * so totalElements and page contents remain accurate.
     */
    @Transactional(readOnly = true)
    public Page<PaymentRequestResponse> getPaymentRequests(UUID userId, String role, String statusStr, Pageable pageable) {
        Instant now = Instant.now();
        boolean isIncoming = !"outgoing".equalsIgnoreCase(role);

        PaymentRequestStatus filterStatus = null;
        if (statusStr != null && !statusStr.isBlank()) {
            try {
                filterStatus = PaymentRequestStatus.valueOf(statusStr.toUpperCase());
            } catch (IllegalArgumentException ignored) {
            }
        }

        Page<PaymentRequest> page;
        if (isIncoming) {
            page = (filterStatus != null)
                    ? paymentRequestRepository.findActiveByPayerIdAndStatus(userId, filterStatus, now, pageable)
                    : paymentRequestRepository.findActiveByPayerId(userId, now, pageable);
        } else {
            page = (filterStatus != null)
                    ? paymentRequestRepository.findActiveByRequesterIdAndStatus(userId, filterStatus, now, pageable)
                    : paymentRequestRepository.findActiveByRequesterId(userId, now, pageable);
        }

        return page.map(req -> PaymentRequestResponse.from(req, now));
    }

    @Transactional(readOnly = true)
    public PaymentRequestResponse getPaymentRequest(UUID requestId, UUID userId) {
        PaymentRequest req = paymentRequestRepository.findById(requestId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Payment request not found: " + requestId));

        if (!req.getPayerId().equals(userId) && !req.getRequesterId().equals(userId)) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Payment request not found or access denied");
        }

        return PaymentRequestResponse.from(req, Instant.now());
    }

    /**
     * Payer accepts request. Executes funds check, hold, and risk scoring transfer at Accept time
     * with no DB transaction held open during the Risk call.
     */
    public TransferResponse acceptPaymentRequest(UUID requestId, UUID payerId) {
        PaymentRequestTxHelper.BeginAcceptResult begin = txHelper.beginAccept(requestId, payerId);
        if (begin.expired()) {
            throw new BusinessException(ErrorCode.REQUEST_EXPIRED, "Payment request has expired");
        }

        CreateTransferRequest transferReq = new CreateTransferRequest(
                begin.requesterId(),
                begin.amount(),
                TransferType.TRANSFER
        );

        TransferResponse transferResponse;
        try {
            transferResponse = transferService.createTransferInternal(payerId, transferReq, requestId);
        } catch (RuntimeException | Error ex) {
            // Section 11.5: revert to PENDING only if Tx1 did not commit a transfer/hold
            txHelper.revertToPendingIfNoTransfer(requestId);
            throw ex;
        }

        txHelper.linkTransferResult(requestId, transferResponse);

        log.info("Payment request {} accepted by payer {}. Resulting transfer: {} with status {}",
                requestId, payerId, transferResponse.id(), transferResponse.status());

        return transferResponse;
    }

    /**
     * Payer declines request.
     */
    public PaymentRequestResponse declinePaymentRequest(UUID requestId, UUID payerId) {
        PaymentRequestTxHelper.TransitionResult result = txHelper.declineOrExpire(requestId, payerId);
        if (result.expired()) {
            throw new BusinessException(ErrorCode.REQUEST_EXPIRED, "Payment request has expired");
        }
        log.info("Payment request {} declined by payer {}", requestId, payerId);
        return PaymentRequestResponse.from(result.request(), Instant.now());
    }

    /**
     * Requester cancels request.
     */
    public PaymentRequestResponse cancelPaymentRequest(UUID requestId, UUID requesterId) {
        PaymentRequestTxHelper.TransitionResult result = txHelper.cancelOrExpire(requestId, requesterId);
        if (result.expired()) {
            throw new BusinessException(ErrorCode.REQUEST_EXPIRED, "Payment request has expired");
        }
        log.info("Payment request {} cancelled by requester {}", requestId, requesterId);
        return PaymentRequestResponse.from(result.request(), Instant.now());
    }

    private void recordStatus(PaymentRequestStatus status) {
        if (metrics != null) {
            metrics.recordPaymentRequestTransition(status);
        }
    }
}
