package com.fintech.transaction.service;

import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.outbox.EventEnvelope;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.dto.PaymentRequestCancelledEvent;
import com.fintech.transaction.dto.PaymentRequestDeclinedEvent;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.metrics.TransactionMetrics;
import com.fintech.transaction.repository.PaymentRequestRepository;
import com.fintech.transaction.repository.TransferRepository;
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
 * Handles short atomic transaction boundaries for live PaymentRequest state transitions
 * so expired states persist cleanly without self-deadlocking and no DB connection is held
 * during Risk HTTP scoring.
 */
@Service
public class PaymentRequestTxHelper {

    private static final Logger log = LoggerFactory.getLogger(PaymentRequestTxHelper.class);

    private final PaymentRequestRepository paymentRequestRepository;
    private final TransferRepository transferRepository;
    private final OutboxService outboxService;
    private final TransactionMetrics metrics;

    public PaymentRequestTxHelper(PaymentRequestRepository paymentRequestRepository,
                                  TransferRepository transferRepository,
                                  OutboxService outboxService) {
        this.paymentRequestRepository = paymentRequestRepository;
        this.transferRepository = transferRepository;
        this.outboxService = outboxService;
        this.metrics = null;
    }

    @Autowired
    public PaymentRequestTxHelper(PaymentRequestRepository paymentRequestRepository,
                                  TransferRepository transferRepository,
                                  OutboxService outboxService,
                                  ObjectProvider<TransactionMetrics> metricsProvider) {
        this.paymentRequestRepository = paymentRequestRepository;
        this.transferRepository = transferRepository;
        this.outboxService = outboxService;
        this.metrics = metricsProvider != null ? metricsProvider.getIfAvailable() : null;
    }

    public record BeginAcceptResult(boolean expired, UUID requesterId, BigDecimal amount) {
    }

    public record TransitionResult(boolean expired, PaymentRequest request) {
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BeginAcceptResult beginAccept(UUID requestId, UUID payerId) {
        PaymentRequest req = paymentRequestRepository.findByIdForUpdate(requestId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Payment request not found: " + requestId));

        if (!req.getPayerId().equals(payerId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "Only the designated payer can accept this payment request");
        }

        if (req.getStatus() != PaymentRequestStatus.PENDING) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION,
                    "Payment request cannot be accepted in status: " + req.getStatus());
        }

        if (req.isExpired(Instant.now())) {
            req.setStatus(PaymentRequestStatus.EXPIRED);
            paymentRequestRepository.save(req);
            recordStatus(PaymentRequestStatus.EXPIRED);
            return new BeginAcceptResult(true, req.getRequesterId(), req.getAmount());
        }

        req.setStatus(PaymentRequestStatus.PROCESSING);
        paymentRequestRepository.save(req);
        recordStatus(PaymentRequestStatus.PROCESSING);
        return new BeginAcceptResult(false, req.getRequesterId(), req.getAmount());
    }

    /**
     * Reverts PROCESSING -> PENDING only if no transfer has been created for this payment request.
     * Prevents double-acceptance if Tx1 already committed a hold/transfer and Tx2 failed.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void revertToPendingIfNoTransfer(UUID requestId) {
        if (transferRepository.existsByPaymentRequestId(requestId)) {
            log.warn("Transfer already exists for payment request {}; preserving PROCESSING status", requestId);
            return;
        }
        paymentRequestRepository.findByIdForUpdate(requestId).ifPresent(req -> {
            if (req.getStatus() == PaymentRequestStatus.PROCESSING) {
                req.setStatus(PaymentRequestStatus.PENDING);
                paymentRequestRepository.save(req);
                recordStatus(PaymentRequestStatus.PENDING);
            }
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void linkTransferResult(UUID requestId, TransferResponse transferResponse) {
        paymentRequestRepository.findByIdForUpdate(requestId).ifPresent(req -> {
            PaymentRequestStatus previous = req.getStatus();
            req.setTransferId(transferResponse.id());
            if (transferResponse.status() != null) {
                switch (transferResponse.status()) {
                    case COMPLETED -> req.setStatus(PaymentRequestStatus.COMPLETED);
                    case REJECTED -> req.setStatus(PaymentRequestStatus.REJECTED);
                    default -> req.setStatus(PaymentRequestStatus.PROCESSING);
                }
            }
            paymentRequestRepository.save(req);
            if (previous != req.getStatus()) {
                recordStatus(req.getStatus());
            }
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TransitionResult declineOrExpire(UUID requestId, UUID payerId) {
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
            req.setStatus(PaymentRequestStatus.EXPIRED);
            req = paymentRequestRepository.save(req);
            recordStatus(PaymentRequestStatus.EXPIRED);
            return new TransitionResult(true, req);
        }

        req.setStatus(PaymentRequestStatus.DECLINED);
        req = paymentRequestRepository.save(req);
        recordStatus(PaymentRequestStatus.DECLINED);

        outboxService.enqueue(new EventEnvelope<>(
                UUID.randomUUID(),
                "transaction.payment_request.declined",
                Instant.now(),
                CorrelationContext.getCorrelationId(),
                new EventEnvelope.Actor(payerId, "CUSTOMER"),
                new EventEnvelope.Resource("PAYMENT_REQUEST", req.getId()),
                new PaymentRequestDeclinedEvent(req.getId(), req.getRequesterId(), payerId, Instant.now())
        ));

        return new TransitionResult(false, req);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TransitionResult cancelOrExpire(UUID requestId, UUID requesterId) {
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
            req.setStatus(PaymentRequestStatus.EXPIRED);
            req = paymentRequestRepository.save(req);
            recordStatus(PaymentRequestStatus.EXPIRED);
            return new TransitionResult(true, req);
        }

        req.setStatus(PaymentRequestStatus.CANCELLED);
        req = paymentRequestRepository.save(req);
        recordStatus(PaymentRequestStatus.CANCELLED);

        outboxService.enqueue(new EventEnvelope<>(
                UUID.randomUUID(),
                "transaction.payment_request.cancelled",
                Instant.now(),
                CorrelationContext.getCorrelationId(),
                new EventEnvelope.Actor(requesterId, "CUSTOMER"),
                new EventEnvelope.Resource("PAYMENT_REQUEST", req.getId()),
                new PaymentRequestCancelledEvent(req.getId(), requesterId, req.getPayerId(), Instant.now())
        ));

        return new TransitionResult(false, req);
    }

    private void recordStatus(PaymentRequestStatus status) {
        if (metrics != null) {
            metrics.recordPaymentRequestTransition(status);
        }
    }
}
