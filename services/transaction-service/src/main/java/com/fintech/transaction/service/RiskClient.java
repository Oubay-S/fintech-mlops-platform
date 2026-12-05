package com.fintech.transaction.service;

import com.fintech.transaction.dto.DecisionRequest;
import com.fintech.transaction.dto.DecisionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.UUID;

@Component
public class RiskClient {

    private static final Logger log = LoggerFactory.getLogger(RiskClient.class);

    private final RestTemplate restTemplate;
    private final String riskUrl;

    public RiskClient(RestTemplateBuilder builder,
                      @Value("${app.risk.url:http://localhost:8084}") String riskUrl) {
        this.restTemplate = builder
                .connectTimeout(Duration.ofMillis(800))
                .readTimeout(Duration.ofMillis(1500))
                .build();
        this.riskUrl = riskUrl;
    }

    /**
     * Calls Risk Service POST /internal/decisions.
     * On connection failure, timeout, or 5xx, falls back to Rule R2 (PENDING_REVIEW with degraded=true).
     */
    public DecisionResponse evaluateTransfer(DecisionRequest request) {
        String endpoint = riskUrl + "/internal/decisions";
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);

            HttpEntity<DecisionRequest> httpEntity = new HttpEntity<>(request, headers);
            ResponseEntity<DecisionResponse> response = restTemplate.postForEntity(endpoint, httpEntity, DecisionResponse.class);

            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                return response.getBody();
            }
        } catch (Exception e) {
            log.warn("Risk service call failed or timed out for transfer {}: {}. Falling back to degraded review (Rule R2)",
                    request.transferId(), e.getMessage());
        }

        // Rule R2 Fallback: Service Degraded
        return new DecisionResponse(
                "PENDING_REVIEW",
                "SERVICE_DEGRADED",
                true,
                UUID.randomUUID()
        );
    }
}
