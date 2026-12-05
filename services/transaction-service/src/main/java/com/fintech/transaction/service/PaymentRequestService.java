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
import com.fintech.transaction.dto.PaymentRequestCancelledEvent;
import com.fintech.transaction.dto.PaymentRequestCreatedEvent;
import com.fintech.transaction.dto.PaymentRequestDeclinedEvent;
import com.fintech.transaction.dto.PaymentRequestResponse;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.repository.PaymentRequestRepository;
import com.fintech.transaction.repository.WalletRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@Service
public class PaymentRequestService {

    private static final Logger log = LoggerFactory.getLogger(PaymentRequestService.class);

    private final PaymentRequestRepository paymentRequestRepository;
    private final WalletRepository walletRepository;
    private final TransferService transferService;
    private final PaymentRequestTxHelper txHelper;
    private final OutboxService outboxService;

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

        // Abuse rate-limit: at most N creations per minute per user
        Instant oneMinuteAgo = Instant.now().minus(1, ChronoUnit.MINUTES);
        long recentCount = paymentRequestRepository.countByRequesterIdAndCreatedAtAfter(requesterId, oneMinuteAgo);
        if (recentCount >= maxRequestsPerMinute) {
            throw new BusinessException(ErrorCode.RATE_LIMITED, "Exceeded maximum of 5 payment requests per minute");
        }

        // Verify wallets and ensure neither party is a Cash Agent
        Wallet requesterWallet = walletRepository.findByUserId(requesterId)
                .orElseThrow(() -> new BusinessException(ErrorCode.PROVISIONING, "Requester wallet not found"));
        Wallet payerWallet = walletRepository.findByUserId(request.payerId())
                .orElseThrow(() -> new BusinessException(ErrorCode.RECEIVER_NOT_FOUND, "Payer wallet not found"));

        if (requesterWallet.getOwnerKind() == AccountKind.AGENT || payerWallet.getOwnerKind() == AccountKind.AGENT) {
            throw new BusinessException(ErrorCode.INVALID_RECEIVER_KIND, "Cash agents cannot participate in payment requests");
        }

        // Only one active PENDING request permitted per (requester, payer) pair
        if (paymentRequestRepository.existsByRequesterIdAndPayerIdAndStatus(requesterId, request.payerId(), PaymentRequestStatus.PENDING)) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION, "A pending payment request already exists between requester and payer");
        }

        Instant expiresAt = Instant.now().plus(requestTtlSeconds, ChronoUnit.SECONDS);
        PaymentRequest paymentRequest = new PaymentRequest(
                UUID.randomUUID(),
                requesterId,
                request.payerId(),
                request.amount(),
                request.note(),
                expiresAt
        );
        paymentRequest = paymentRequestRepository.save(paymentRequest);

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
     * Server-side filtering: never returns expired requests as PENDING.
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

        Page<PaymentRequest> rawPage;
        if (isIncoming) {
            if (filterStatus != null) {
                rawPage = paymentRequestRepository.findByPayerIdAndStatusOrderByCreatedAtDesc(userId, filterStatus, pageable);
            } else {
                rawPage = paymentRequestRepository.findByPayerIdOrderByCreatedAtDesc(userId, pageable);
            }
        } else {
            if (filterStatus != null) {
                rawPage = paymentRequestRepository.findByRequesterIdAndStatusOrderByCreatedAtDesc(userId, filterStatus, pageable);
            } else {
                rawPage = paymentRequestRepository.findByRequesterIdOrderByCreatedAtDesc(userId, pageable);
            }
        }

        // Server-side filter out expired PENDING requests
        List<PaymentRequestResponse> filtered = rawPage.getContent().stream()
                .filter(req -> !(req.getStatus() == PaymentRequestStatus.PENDING && req.isExpired(now)))
                .map(req -> PaymentRequestResponse.from(req, now))
                .toList();

        return new PageImpl<>(filtered, pageable, rawPage.getTotalElements());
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
            // Section 11.5: if insufficient funds / pre-hold validation fails, request stays PENDING until expiry
            txHelper.revertToPending(requestId);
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
    @Transactional
    public PaymentRequestResponse declinePaymentRequest(UUID requestId, UUID payerId) {
        PaymentRequest req = paymentRequestRepository.findByIdForUpdate(requestId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Payment request not found: " + requestId));

        if (!req.getPayerId().equals(payerId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Only the designated payer can decline this request");
        }

        if (req.getStatus() != PaymentRequestStatus.PENDING) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Payment request cannot be declined in status: " + req.getStatus());
        }

        if (req.isExpired(Instant.now())) {
            txHelper.markExpired(requestId);
            throw new BusinessException(ErrorCode.REQUEST_EXPIRED, "Payment request has expired");
        }

        req.setStatus(PaymentRequestStatus.DECLINED);
        req = paymentRequestRepository.save(req);

        outboxService.enqueue(new EventEnvelope<>(
                UUID.randomUUID(),
                "transaction.payment_request.declined",
                Instant.now(),
                CorrelationContext.getCorrelationId(),
                new EventEnvelope.Actor(payerId, "CUSTOMER"),
                new EventEnvelope.Resource("PAYMENT_REQUEST", req.getId()),
                new PaymentRequestDeclinedEvent(req.getId(), req.getRequesterId(), payerId, Instant.now())
        ));

        log.info("Payment request {} declined by payer {}", requestId, payerId);
        return PaymentRequestResponse.from(req, Instant.now());
    }

    /**
     * Requester cancels request.
     */
    @Transactional
    public PaymentRequestResponse cancelPaymentRequest(UUID requestId, UUID requesterId) {
        PaymentRequest req = paymentRequestRepository.findByIdForUpdate(requestId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Payment request not found: " + requestId));

        if (!req.getRequesterId().equals(requesterId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Only the requester can cancel this request");
        }

        if (req.getStatus() != PaymentRequestStatus.PENDING) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Payment request cannot be cancelled in status: " + req.getStatus());
        }

        if (req.isExpired(Instant.now())) {
            txHelper.markExpired(requestId);
            throw new BusinessException(ErrorCode.REQUEST_EXPIRED, "Payment request has expired");
        }

        req.setStatus(PaymentRequestStatus.CANCELLED);
        req = paymentRequestRepository.save(req);

        outboxService.enqueue(new EventEnvelope<>(
                UUID.randomUUID(),
                "transaction.payment_request.cancelled",
                Instant.now(),
                CorrelationContext.getCorrelationId(),
                new EventEnvelope.Actor(requesterId, "CUSTOMER"),
                new EventEnvelope.Resource("PAYMENT_REQUEST", req.getId()),
                new PaymentRequestCancelledEvent(req.getId(), requesterId, req.getPayerId(), Instant.now())
        ));

        log.info("Payment request {} cancelled by requester {}", requestId, requesterId);
        return PaymentRequestResponse.from(req, Instant.now());
    }
}
