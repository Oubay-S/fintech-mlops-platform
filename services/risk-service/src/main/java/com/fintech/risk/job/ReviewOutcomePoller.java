package com.fintech.risk.job;

import com.fintech.platform.security.ServiceTokenProvider;
import com.fintech.risk.domain.ReviewOutcomeOutbox;
import com.fintech.risk.dto.ReviewOutcomePayload;
import com.fintech.risk.repository.ReviewOutcomeOutboxRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.List;

/**
 * Multi-replica safe poller delivering reliable HTTP review-outcome commands from
 * {@code review_outcome_outbox} to {@code transaction-service}
 * ({@code POST /internal/transfers/{id}/review-outcome}) with DB-persisted exponential backoff
 * ({@code next_attempt_at}) until 2xx ACK.
 */
@Component
public class ReviewOutcomePoller {

    private static final Logger log = LoggerFactory.getLogger(ReviewOutcomePoller.class);
    private static final int BATCH_SIZE = 100;

    private final ReviewOutcomeOutboxRepository repository;
    private final RestTemplate restTemplate;
    private final String transactionUrl;
    private final ObjectProvider<ServiceTokenProvider> serviceTokenProvider;
    private final Counter deliveryFailureCounter;
    private final TransactionTemplate txTemplate;

    @Autowired
    public ReviewOutcomePoller(ReviewOutcomeOutboxRepository repository,
                               @Value("${app.services.transaction-url:http://localhost:8083}") String transactionUrl,
                               ObjectProvider<ServiceTokenProvider> serviceTokenProvider,
                               ObjectProvider<MeterRegistry> meterRegistryProvider,
                               ObjectProvider<PlatformTransactionManager> transactionManagerProvider) {
        this(repository, createRestTemplate(), transactionUrl, serviceTokenProvider,
                meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null,
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null);
    }

    public ReviewOutcomePoller(ReviewOutcomeOutboxRepository repository,
                               RestTemplate restTemplate,
                               String transactionUrl,
                               ObjectProvider<ServiceTokenProvider> serviceTokenProvider,
                               MeterRegistry meterRegistry) {
        this(repository, restTemplate, transactionUrl, serviceTokenProvider, meterRegistry, null);
    }

    public ReviewOutcomePoller(ReviewOutcomeOutboxRepository repository,
                               RestTemplate restTemplate,
                               String transactionUrl,
                               ObjectProvider<ServiceTokenProvider> serviceTokenProvider,
                               MeterRegistry meterRegistry,
                               PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.restTemplate = restTemplate;
        this.transactionUrl = transactionUrl.endsWith("/")
                ? transactionUrl.substring(0, transactionUrl.length() - 1)
                : transactionUrl;
        this.serviceTokenProvider = serviceTokenProvider;
        if (meterRegistry != null) {
            Gauge.builder("fintech_review_outcome_outbox_pending", repository, ReviewOutcomeOutboxRepository::countByDeliveredAtIsNull)
                    .description("Number of undelivered review outcome HTTP commands waiting in review_outcome_outbox")
                    .register(meterRegistry);
            this.deliveryFailureCounter = Counter.builder("fintech_outbox_delivery_failures_total")
                    .description("Total number of failed outbox event delivery attempts")
                    .tag("target", "http_review_outcome")
                    .register(meterRegistry);
        } else {
            this.deliveryFailureCounter = null;
        }
        if (transactionManager != null) {
            this.txTemplate = new TransactionTemplate(transactionManager);
            this.txTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        } else {
            this.txTemplate = null;
        }
    }

    /**
     * Fetches pending rows in a short transaction, performs HTTP callbacks OUTSIDE any DB
     * transaction/lock so slow downstream calls never hold locks or exhaust the pool, and
     * persists each delivery/failure update in its own short transaction.
     */
    @Scheduled(fixedDelayString = "${app.risk.review.outcome-poller-ms:1000}")
    public void pollAndDeliver() {
        Instant now = Instant.now();

        List<ReviewOutcomeOutbox> pending = fetchPendingBatch(now);
        if (pending == null || pending.isEmpty()) {
            return;
        }

        for (ReviewOutcomeOutbox row : pending) {
            try {
                deliverRow(row);
                Instant deliveredAt = Instant.now();
                row.setDeliveredAt(deliveredAt);
                persistOutcome(row, true, deliveredAt, null);
                log.info("Delivered review outcome {} for transfer {} (case {})",
                        row.getOutcome(), row.getTransferId(), row.getCaseId());
            } catch (Exception ex) {
                int nextAttempts = row.getAttempts() + 1;
                long backoffSeconds = (long) Math.min(Math.pow(2, nextAttempts), 300);
                Instant nextAttemptAt = Instant.now().plusSeconds(backoffSeconds);
                row.setAttempts(nextAttempts);
                row.setNextAttemptAt(nextAttemptAt);
                if (deliveryFailureCounter != null) {
                    deliveryFailureCounter.increment();
                }
                persistOutcome(row, false, null, nextAttemptAt);
                log.warn("Failed to deliver review outcome {} for transfer {} (attempt {}). Retrying at {}: {}",
                        row.getOutcome(), row.getTransferId(), nextAttempts, nextAttemptAt, ex.getMessage());
            }
        }
    }

    private List<ReviewOutcomeOutbox> fetchPendingBatch(Instant now) {
        if (txTemplate == null) {
            return repository.findDuePendingOutcomes(now, PageRequest.of(0, BATCH_SIZE));
        }
        return txTemplate.execute(status -> repository.findDuePendingOutcomes(now, PageRequest.of(0, BATCH_SIZE)));
    }

    private void persistOutcome(ReviewOutcomeOutbox row, boolean delivered, Instant deliveredAt, Instant nextAttemptAt) {
        if (txTemplate == null) {
            repository.saveAll(List.of(row));
            return;
        }
        txTemplate.executeWithoutResult(status -> {
            if (row.getId() != null) {
                repository.findById(row.getId()).ifPresent(managed -> {
                    if (delivered) {
                        if (managed.getDeliveredAt() == null) {
                            managed.setDeliveredAt(deliveredAt);
                        }
                    } else {
                        int attempts = managed.getAttempts() + 1;
                        long backoffSeconds = (long) Math.min(Math.pow(2, attempts), 300);
                        managed.setAttempts(attempts);
                        managed.setNextAttemptAt(nextAttemptAt != null
                                ? nextAttemptAt
                                : Instant.now().plusSeconds(backoffSeconds));
                    }
                    repository.save(managed);
                });
            } else {
                repository.save(row);
            }
        });
    }

    private void deliverRow(ReviewOutcomeOutbox row) {
        String endpoint = transactionUrl + "/internal/transfers/" + row.getTransferId() + "/review-outcome";

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Event-Id", row.getEventId().toString());
        if (row.getCorrelationId() != null && !row.getCorrelationId().isBlank()) {
            headers.set("X-Correlation-Id", row.getCorrelationId());
        }
        if (serviceTokenProvider != null) {
            ServiceTokenProvider provider = serviceTokenProvider.getIfAvailable();
            if (provider != null) {
                headers.setBearerAuth(provider.getServiceToken());
            }
        }

        ReviewOutcomePayload payload = new ReviewOutcomePayload(row.getOutcome().name(), row.getCaseId());
        ResponseEntity<Void> response = restTemplate.postForEntity(endpoint, new HttpEntity<>(payload, headers), Void.class);
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new IllegalStateException("Review outcome callback failed with status " + response.getStatusCode());
        }
    }

    private static RestTemplate createRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(1500);
        factory.setReadTimeout(3000);
        return new RestTemplate(factory);
    }
}
