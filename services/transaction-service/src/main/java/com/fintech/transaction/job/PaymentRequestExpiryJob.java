package com.fintech.transaction.job;

import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.outbox.EventEnvelope;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.domain.TransferStatus;
import com.fintech.transaction.dto.PaymentRequestExpiredEvent;
import com.fintech.transaction.metrics.TransactionMetrics;
import com.fintech.transaction.repository.PaymentRequestRepository;
import com.fintech.transaction.repository.TransferRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
public class PaymentRequestExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentRequestExpiryJob.class);

    private final PaymentRequestRepository paymentRequestRepository;
    private final TransferRepository transferRepository;
    private final OutboxService outboxService;
    private final TransactionMetrics metrics;

    @Value("${app.reconciler.stuck-after-seconds:120}")
    private long stuckAfterSeconds;

    public PaymentRequestExpiryJob(PaymentRequestRepository paymentRequestRepository,
                                   TransferRepository transferRepository,
                                   OutboxService outboxService) {
        this.paymentRequestRepository = paymentRequestRepository;
        this.transferRepository = transferRepository;
        this.outboxService = outboxService;
        this.metrics = null;
    }

    @Autowired
    public PaymentRequestExpiryJob(PaymentRequestRepository paymentRequestRepository,
                                   TransferRepository transferRepository,
                                   OutboxService outboxService,
                                   ObjectProvider<TransactionMetrics> metricsProvider) {
        this.paymentRequestRepository = paymentRequestRepository;
        this.transferRepository = transferRepository;
        this.outboxService = outboxService;
        this.metrics = metricsProvider != null ? metricsProvider.getIfAvailable() : null;
    }

    @Scheduled(fixedDelayString = "${app.request.expiry-check-ms:30000}")
    @Transactional
    public void expirePendingPaymentRequests() {
        Instant now = Instant.now();

        expireStalePendingRequests(now);
        recoverStuckProcessingRequests(now);
    }

    private void expireStalePendingRequests(Instant now) {
        List<PaymentRequest> expired = paymentRequestRepository.findExpiredPendingRequestsForUpdate(now, PageRequest.of(0, 200));

        if (expired.isEmpty()) {
            return;
        }

        log.info("Expiring {} pending payment request(s) past TTL", expired.size());

        for (PaymentRequest req : expired) {
            if (req.getStatus() != PaymentRequestStatus.PENDING || !req.isExpired(now)) {
                continue;
            }
            markExpiredAndNotify(req, now);
        }
    }

    private void recoverStuckProcessingRequests(Instant now) {
        Instant stuckBefore = now.minus(stuckAfterSeconds, ChronoUnit.SECONDS);
        List<PaymentRequest> stuck = paymentRequestRepository.findStuckProcessingRequestsForUpdate(stuckBefore, PageRequest.of(0, 200));

        if (stuck.isEmpty()) {
            return;
        }

        log.info("Recovering {} stuck PROCESSING payment request(s) without transfer_id older than {}s",
                stuck.size(), stuckAfterSeconds);

        for (PaymentRequest req : stuck) {
            if (req.getStatus() != PaymentRequestStatus.PROCESSING || req.getTransferId() != null) {
                continue;
            }

            // Guard: check whether Tx1 already created a Transfer before a crash between Tx1 and linkTransferResult
            Optional<Transfer> existingTransfer = transferRepository.findFirstByPaymentRequestIdOrderByCreatedAtDesc(req.getId());
            if (existingTransfer.isPresent()) {
                Transfer transfer = existingTransfer.get();
                req.setTransferId(transfer.getId());
                if (transfer.getStatus() == TransferStatus.COMPLETED) {
                    req.setStatus(PaymentRequestStatus.COMPLETED);
                    recordStatus(PaymentRequestStatus.COMPLETED);
                } else if (transfer.getStatus() == TransferStatus.REJECTED) {
                    req.setStatus(PaymentRequestStatus.REJECTED);
                    recordStatus(PaymentRequestStatus.REJECTED);
                }
                paymentRequestRepository.save(req);
                log.info("Healed PROCESSING payment request {} with existing transfer {} (status={})",
                        req.getId(), transfer.getId(), req.getStatus());
                continue;
            }

            if (req.isExpired(now)) {
                markExpiredAndNotify(req, now);
            } else {
                req.setStatus(PaymentRequestStatus.PENDING);
                paymentRequestRepository.save(req);
                recordStatus(PaymentRequestStatus.PENDING);
                log.info("Reverted stuck PROCESSING payment request {} back to PENDING (no transfer created, TTL remaining)",
                        req.getId());
            }
        }
    }

    private void markExpiredAndNotify(PaymentRequest req, Instant now) {
        req.setStatus(PaymentRequestStatus.EXPIRED);
        paymentRequestRepository.save(req);
        recordStatus(PaymentRequestStatus.EXPIRED);

        outboxService.enqueue(new EventEnvelope<>(
                UUID.randomUUID(),
                "transaction.payment_request.expired",
                now,
                CorrelationContext.getCorrelationId(),
                new EventEnvelope.Actor(req.getRequesterId(), "CUSTOMER"),
                new EventEnvelope.Resource("PAYMENT_REQUEST", req.getId()),
                new PaymentRequestExpiredEvent(req.getId(), req.getRequesterId(), req.getPayerId(), now)
        ));
    }

    private void recordStatus(PaymentRequestStatus status) {
        if (metrics != null) {
            metrics.recordPaymentRequestTransition(status);
        }
    }
}
