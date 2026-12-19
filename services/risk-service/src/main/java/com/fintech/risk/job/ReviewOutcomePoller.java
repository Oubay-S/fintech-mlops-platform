package com.fintech.risk.job;

import com.fintech.platform.security.ServiceTokenProvider;
import com.fintech.risk.domain.ReviewOutcomeOutbox;
import com.fintech.risk.dto.ReviewOutcomePayload;
import com.fintech.risk.repository.ReviewOutcomeOutboxRepository;
import io.micrometer.core.instrument.Counter;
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
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-replica safe poller delivering reliable HTTP review-outcome commands from
 * {@code risk.review_outcome_outbox} to {@code transaction-service}
 * ({@code POST /internal/transfers/{id}/review-outcome}) with exponential backoff until 2xx ACK.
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
    private final Map<UUID, Instant> retrySchedule = new ConcurrentHashMap<>();

    @Autowired
    public ReviewOutcomePoller(ReviewOutcomeOutboxRepository repository,
                               @Value("${app.services.transaction-url:http://localhost:8083}") String transactionUrl,
                               ObjectProvider<ServiceTokenProvider> serviceTokenProvider,
                               ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this(repository, createRestTemplate(), transactionUrl, serviceTokenProvider,
                meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null);
    }

    public ReviewOutcomePoller(ReviewOutcomeOutboxRepository repository,
                               RestTemplate restTemplate,
                               String transactionUrl,
                               ObjectProvider<ServiceTokenProvider> serviceTokenProvider,
                               MeterRegistry meterRegistry) {
        this.repository = repository;
        this.restTemplate = restTemplate;
        this.transactionUrl = transactionUrl.endsWith("/")
                ? transactionUrl.substring(0, transactionUrl.length() - 1)
                : transactionUrl;
        this.serviceTokenProvider = serviceTokenProvider;
        this.deliveryFailureCounter = meterRegistry != null
                ? Counter.builder("fintech_outbox_delivery_failures_total")
                .description("Total number of failed outbox event delivery attempts")
                .tag("target", "http_review_outcome")
                .register(meterRegistry)
                : null;
    }

    @Scheduled(fixedDelayString = "${app.risk.review.outcome-poller-ms:1000}")
    @Transactional
    public void pollAndDeliver() {
        Instant now = Instant.now();
        retrySchedule.entrySet().removeIf(entry -> now.isAfter(entry.getValue()));

        List<ReviewOutcomeOutbox> pending = retrySchedule.isEmpty()
                ? repository.findPendingOutcomes(PageRequest.of(0, BATCH_SIZE))
                : repository.findPendingOutcomesExcluding(retrySchedule.keySet(), PageRequest.of(0, BATCH_SIZE));

        if (pending.isEmpty()) {
            return;
        }

        for (ReviewOutcomeOutbox row : pending) {
            try {
                deliverRow(row);
                row.setDeliveredAt(Instant.now());
                retrySchedule.remove(row.getEventId());
                log.info("Delivered review outcome {} for transfer {} (case {})",
                        row.getOutcome(), row.getTransferId(), row.getCaseId());
            } catch (Exception ex) {
                row.setAttempts(row.getAttempts() + 1);
                if (deliveryFailureCounter != null) {
                    deliveryFailureCounter.increment();
                }
                long backoffSeconds = (long) Math.min(Math.pow(2, row.getAttempts()), 300);
                retrySchedule.put(row.getEventId(), Instant.now().plusSeconds(backoffSeconds));
                log.warn("Failed to deliver review outcome {} for transfer {} (attempt {}). Retrying in {}s: {}",
                        row.getOutcome(), row.getTransferId(), row.getAttempts(), backoffSeconds, ex.getMessage());
            }
        }

        repository.saveAll(pending);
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
