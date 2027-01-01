package com.fintech.transaction.service;

import com.fintech.platform.security.ServiceTokenProvider;
import com.fintech.transaction.dto.DecisionRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.metrics.TransactionMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.UUID;

@Component
public class RiskClient {

    private static final Logger log = LoggerFactory.getLogger(RiskClient.class);

    private final RestTemplate restTemplate;
    private final String riskUrl;
    private final ObjectProvider<ServiceTokenProvider> serviceTokenProvider;
    private final ObjectProvider<TransactionMetrics> metricsProvider;

    public RiskClient(RestTemplateBuilder builder,
                      @Value("${app.risk.url:http://localhost:8084}") String riskUrl,
                      ObjectProvider<ServiceTokenProvider> serviceTokenProvider,
                      ObjectProvider<TransactionMetrics> metricsProvider) {
        this(builder, riskUrl, 800, 3000, serviceTokenProvider, metricsProvider);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RiskClient(RestTemplateBuilder builder,
                      @Value("${app.risk.url:http://localhost:8084}") String riskUrl,
                      @Value("${app.risk.connect-timeout-ms:800}") int connectTimeoutMs,
                      @Value("${app.risk.read-timeout-ms:3000}") int readTimeoutMs,
                      ObjectProvider<ServiceTokenProvider> serviceTokenProvider,
                      ObjectProvider<TransactionMetrics> metricsProvider) {
        this.restTemplate = builder
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .readTimeout(Duration.ofMillis(readTimeoutMs))
                .build();
        this.riskUrl = riskUrl;
        this.serviceTokenProvider = serviceTokenProvider;
        this.metricsProvider = metricsProvider;
    }

    /**
     * Calls Risk Service POST /internal/decisions with a SERVICE bearer token when configured.
     *
     * <p>Auth errors (401/403) are logged loudly at ERROR and counted via
     * {@code fintech_risk_auth_failures_total} so broken M2M credentials never hide silently
     * behind routine {@code SERVICE_DEGRADED} warnings. Still falls back to {@code PENDING_REVIEW}
     * so funds held by Tx1 remain safely reserved rather than being lost.
     */
    public DecisionResponse evaluateTransfer(DecisionRequest request) {
        String endpoint = riskUrl + "/internal/decisions";
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);

            if (serviceTokenProvider != null) {
                ServiceTokenProvider provider = serviceTokenProvider.getIfAvailable();
                if (provider != null) {
                    headers.setBearerAuth(provider.getServiceToken());
                }
            }

            HttpEntity<DecisionRequest> httpEntity = new HttpEntity<>(request, headers);
            ResponseEntity<DecisionResponse> response = restTemplate.postForEntity(endpoint, httpEntity, DecisionResponse.class);

            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                return response.getBody();
            }
        } catch (HttpServerErrorException.ServiceUnavailable e) {
            String retryAfter = e.getResponseHeaders() != null
                    ? e.getResponseHeaders().getFirst(HttpHeaders.RETRY_AFTER)
                    : null;
            TransactionMetrics metrics = metricsProvider != null ? metricsProvider.getIfAvailable() : null;
            if (metrics != null) {
                metrics.recordRiskBackpressure();
            }
            // V2.3 backpressure contract: never hold sender funds waiting for Retry-After (30s >> 3s budget).
            // Release Tx1 hold cleanly as REJECTED/SYSTEM_ERROR; clients retry as a new transfer with a fresh key.
            log.warn("Risk service review queue backpressure (503, Retry-After={}) for transfer {}: releasing Tx1 hold as REJECTED/SYSTEM_ERROR",
                    retryAfter != null ? retryAfter + "s" : "unspecified", request.transferId());
            return new DecisionResponse(
                    "REJECTED",
                    "SYSTEM_ERROR",
                    true,
                    null
            );
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            String status = String.valueOf(e.getStatusCode().value());
            log.error("M2M AUTH FAILURE ({}) calling risk-service for transfer {}: check service-token config and auth.service_clients!",
                    status, request.transferId(), e);
            TransactionMetrics metrics = metricsProvider != null ? metricsProvider.getIfAvailable() : null;
            if (metrics != null) {
                metrics.recordRiskAuthFailure(status);
            }
        } catch (Exception e) {
            log.warn("Risk service call failed or timed out for transfer {}: {}. Falling back to degraded review (Rule R2)",
                    request.transferId(), e.getMessage());
        }

        // Rule R2 Fallback: Service Degraded (keeps Tx1 hold safe)
        return new DecisionResponse(
                "PENDING_REVIEW",
                "SERVICE_DEGRADED",
                true,
                UUID.randomUUID()
        );
    }
}
