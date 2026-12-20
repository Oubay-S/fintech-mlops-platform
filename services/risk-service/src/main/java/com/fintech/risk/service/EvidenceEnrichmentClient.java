package com.fintech.risk.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.security.ServiceTokenProvider;
import com.fintech.risk.dto.MlPredictResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Best-effort evidence enrichment client for analyst review cases.
 * Fetches party profiles from {@code customer-service} and recent activity summaries
 * from {@code transaction-service} outside any database transaction.
 *
 * <p>If any enrichment call fails, the case is still created with {@code snapshot_partial=true}
 * and re-enriched automatically on first analyst view.
 */
@Component
public class EvidenceEnrichmentClient {

    private static final Logger log = LoggerFactory.getLogger(EvidenceEnrichmentClient.class);

    private final RestTemplate restTemplate;
    private final ObjectMapper objectMapper;
    private final String customerUrl;
    private final String transactionUrl;
    private final ObjectProvider<ServiceTokenProvider> serviceTokenProvider;

    @Autowired
    public EvidenceEnrichmentClient(
            ObjectMapper objectMapper,
            @Value("${app.services.customer-url:http://localhost:8082}") String customerUrl,
            @Value("${app.services.transaction-url:http://localhost:8083}") String transactionUrl,
            @Value("${app.services.enrichment-connect-timeout-ms:500}") int connectTimeoutMs,
            @Value("${app.services.enrichment-read-timeout-ms:1000}") int readTimeoutMs,
            ObjectProvider<ServiceTokenProvider> serviceTokenProvider) {
        this(createRestTemplate(connectTimeoutMs, readTimeoutMs), objectMapper, customerUrl, transactionUrl, serviceTokenProvider);
    }

    public EvidenceEnrichmentClient(RestTemplate restTemplate,
                                    ObjectMapper objectMapper,
                                    String customerUrl,
                                    String transactionUrl,
                                    ObjectProvider<ServiceTokenProvider> serviceTokenProvider) {
        this.restTemplate = restTemplate;
        this.objectMapper = objectMapper;
        this.customerUrl = stripTrailingSlash(customerUrl);
        this.transactionUrl = stripTrailingSlash(transactionUrl);
        this.serviceTokenProvider = serviceTokenProvider;
    }

    public record SnapshotResult(String snapshotJson, boolean partial) {
    }

    /**
     * Builds the base case snapshot synchronously with ZERO downstream HTTP calls so
     * {@code POST /internal/decisions} stays strictly within the §17.4 latency budget.
     * Party profiles and activity summaries are populated lazily (outside any DB tx)
     * on first {@code GET /risk/cases/{id}} view (Plan V2.3 §11.8).
     */
    public SnapshotResult buildBaseSnapshot(UUID transferId,
                                            UUID senderId,
                                            UUID receiverId,
                                            BigDecimal amount,
                                            String transferType,
                                            BigDecimal balanceRatio,
                                            DecisionPolicyEvaluator.PolicyResult policyResult,
                                            MlPredictResponse mlResponse) {
        ObjectNode root = createBaseNode(transferId, senderId, receiverId, amount, transferType, balanceRatio, policyResult, mlResponse);
        return new SnapshotResult(toJson(root), true);
    }

    public SnapshotResult buildSnapshot(UUID transferId,
                                        UUID senderId,
                                        UUID receiverId,
                                        BigDecimal amount,
                                        String transferType,
                                        BigDecimal balanceRatio,
                                        DecisionPolicyEvaluator.PolicyResult policyResult,
                                        MlPredictResponse mlResponse) {
        ObjectNode root = createBaseNode(transferId, senderId, receiverId, amount, transferType, balanceRatio, policyResult, mlResponse);
        boolean partial = populatePartyEvidence(root, senderId, receiverId);
        root.put("enrichedAt", Instant.now().toString());
        return new SnapshotResult(toJson(root), partial);
    }

    private ObjectNode createBaseNode(UUID transferId,
                                      UUID senderId,
                                      UUID receiverId,
                                      BigDecimal amount,
                                      String transferType,
                                      BigDecimal balanceRatio,
                                      DecisionPolicyEvaluator.PolicyResult policyResult,
                                      MlPredictResponse mlResponse) {
        ObjectNode root = objectMapper.createObjectNode();

        ObjectNode transferNode = root.putObject("transfer");
        transferNode.put("id", transferId.toString());
        transferNode.put("senderId", senderId.toString());
        transferNode.put("receiverId", receiverId.toString());
        transferNode.put("amount", amount);
        transferNode.put("type", transferType);
        if (balanceRatio != null) {
            transferNode.put("balanceRatio", balanceRatio);
        }
        transferNode.put("matchedRule", policyResult.matchedRule());

        ObjectNode modelNode = root.putObject("modelOutput");
        modelNode.put("decision", policyResult.decision().name());
        if (policyResult.reasonCode() != null) {
            modelNode.put("reasonCode", policyResult.reasonCode().name());
        }
        modelNode.put("degraded", policyResult.degraded());
        modelNode.put("scored", policyResult.scored());
        if (mlResponse != null) {
            if (mlResponse.fraudProbability() != null) {
                modelNode.put("fraudProbability", mlResponse.fraudProbability());
            }
            if (mlResponse.uncertainty() != null) {
                modelNode.set("uncertainty", objectMapper.valueToTree(mlResponse.uncertainty()));
            }
            if (mlResponse.model() != null) {
                modelNode.set("model", objectMapper.valueToTree(mlResponse.model()));
            }
            if (mlResponse.explanations() != null) {
                modelNode.set("explanations", objectMapper.valueToTree(mlResponse.explanations()));
            }
            if (mlResponse.inferenceMs() != null) {
                modelNode.put("inferenceMs", mlResponse.inferenceMs());
            }
        }
        return root;
    }

    /**
     * Re-enriches an existing partial snapshot on first analyst view.
     */
    public SnapshotResult reEnrichSnapshot(String existingSnapshotJson, UUID senderId, UUID receiverId) {
        ObjectNode root;
        try {
            JsonNode parsed = objectMapper.readTree(existingSnapshotJson);
            root = parsed instanceof ObjectNode obj ? obj : objectMapper.createObjectNode();
        } catch (Exception ex) {
            root = objectMapper.createObjectNode();
        }
        boolean partial = populatePartyEvidence(root, senderId, receiverId);
        root.put("enrichedAt", Instant.now().toString());
        return new SnapshotResult(toJson(root), partial);
    }

    private boolean populatePartyEvidence(ObjectNode root, UUID senderId, UUID receiverId) {
        boolean partial = false;
        partial |= attachJson(root, "senderProfile", customerUrl + "/internal/customers/" + senderId);
        partial |= attachJson(root, "receiverProfile", customerUrl + "/internal/customers/" + receiverId);
        partial |= attachJson(root, "senderActivity", transactionUrl + "/internal/users/" + senderId + "/activity-summary");
        partial |= attachJson(root, "receiverActivity", transactionUrl + "/internal/users/" + receiverId + "/activity-summary");
        return partial;
    }

    private boolean attachJson(ObjectNode root, String fieldName, String url) {
        try {
            HttpHeaders headers = new HttpHeaders();
            String corrId = CorrelationContext.getCorrelationId();
            if (corrId != null && !corrId.isBlank()) {
                headers.set("X-Correlation-Id", corrId);
            }
            if (serviceTokenProvider != null) {
                ServiceTokenProvider provider = serviceTokenProvider.getIfAvailable();
                if (provider != null) {
                    headers.setBearerAuth(provider.getServiceToken());
                }
            }
            ResponseEntity<JsonNode> resp = restTemplate.exchange(url, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
            if (resp.getStatusCode().is2xxSuccessful() && resp.getBody() != null) {
                root.set(fieldName, resp.getBody());
                return false;
            }
            return true;
        } catch (Exception ex) {
            log.warn("Best-effort evidence enrichment failed for '{}' ({}): {}", fieldName, url, ex.getMessage());
            return true;
        }
    }

    private String toJson(ObjectNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static String stripTrailingSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private static RestTemplate createRestTemplate(int connectTimeoutMs, int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        return new RestTemplate(factory);
    }
}
