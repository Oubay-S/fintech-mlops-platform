package com.fintech.transaction.service;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.repository.PaymentRequestRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.UUID;

/**
 * Handles short atomic transaction boundaries for live PaymentRequest state transitions
 * so expired states persist cleanly and no DB connection is held during Risk HTTP scoring.
 */
@Service
public class PaymentRequestTxHelper {

    private final PaymentRequestRepository paymentRequestRepository;

    public PaymentRequestTxHelper(PaymentRequestRepository paymentRequestRepository) {
        this.paymentRequestRepository = paymentRequestRepository;
    }

    public record BeginAcceptResult(boolean expired, UUID requesterId, java.math.BigDecimal amount) {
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
            return new BeginAcceptResult(true, req.getRequesterId(), req.getAmount());
        }

        req.setStatus(PaymentRequestStatus.PROCESSING);
        paymentRequestRepository.save(req);
        return new BeginAcceptResult(false, req.getRequesterId(), req.getAmount());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void revertToPending(UUID requestId) {
        paymentRequestRepository.findByIdForUpdate(requestId).ifPresent(req -> {
            if (req.getStatus() == PaymentRequestStatus.PROCESSING) {
                req.setStatus(PaymentRequestStatus.PENDING);
                paymentRequestRepository.save(req);
            }
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void linkTransferResult(UUID requestId, TransferResponse transferResponse) {
        paymentRequestRepository.findByIdForUpdate(requestId).ifPresent(req -> {
            req.setTransferId(transferResponse.id());
            if (transferResponse.status() != null) {
                switch (transferResponse.status()) {
                    case COMPLETED -> req.setStatus(PaymentRequestStatus.COMPLETED);
                    case REJECTED -> req.setStatus(PaymentRequestStatus.REJECTED);
                    default -> req.setStatus(PaymentRequestStatus.PROCESSING);
                }
            }
            paymentRequestRepository.save(req);
        });
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markExpired(UUID requestId) {
        paymentRequestRepository.findByIdForUpdate(requestId).ifPresent(req -> {
            if (req.getStatus() == PaymentRequestStatus.PENDING) {
                req.setStatus(PaymentRequestStatus.EXPIRED);
                paymentRequestRepository.save(req);
            }
        });
    }
}
