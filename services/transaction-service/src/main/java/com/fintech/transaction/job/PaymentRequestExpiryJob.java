package com.fintech.transaction.job;

import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.outbox.EventEnvelope;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.dto.PaymentRequestExpiredEvent;
import com.fintech.transaction.repository.PaymentRequestRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class PaymentRequestExpiryJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentRequestExpiryJob.class);

    private final PaymentRequestRepository paymentRequestRepository;
    private final OutboxService outboxService;

    public PaymentRequestExpiryJob(PaymentRequestRepository paymentRequestRepository, OutboxService outboxService) {
        this.paymentRequestRepository = paymentRequestRepository;
        this.outboxService = outboxService;
    }

    @Scheduled(fixedDelayString = "${app.request.expiry-check-ms:30000}")
    @Transactional
    public void expirePendingPaymentRequests() {
        Instant now = Instant.now();
        List<PaymentRequest> expired = paymentRequestRepository.findExpiredPendingRequestsForUpdate(now, PageRequest.of(0, 200));

        if (expired.isEmpty()) {
            return;
        }

        log.info("Expiring {} pending payment request(s) past TTL", expired.size());

        for (PaymentRequest req : expired) {
            if (req.getStatus() != PaymentRequestStatus.PENDING || !req.isExpired(now)) {
                continue;
            }
            req.setStatus(PaymentRequestStatus.EXPIRED);
            paymentRequestRepository.save(req);

            outboxService.enqueue(new EventEnvelope<>(
                    UUID.randomUUID(),
                    "transaction.payment_request.expired",
                    Instant.now(),
                    CorrelationContext.getCorrelationId(),
                    new EventEnvelope.Actor(req.getRequesterId(), "CUSTOMER"),
                    new EventEnvelope.Resource("PAYMENT_REQUEST", req.getId()),
                    new PaymentRequestExpiredEvent(req.getId(), req.getRequesterId(), req.getPayerId(), Instant.now())
            ));
        }
    }
}
