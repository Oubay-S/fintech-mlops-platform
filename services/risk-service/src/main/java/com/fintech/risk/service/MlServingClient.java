package com.fintech.risk.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.risk.dto.DecisionRequest;
import com.fintech.risk.dto.MlPredictRequest;
import com.fintech.risk.dto.MlPredictResponse;
import com.fintech.risk.metrics.RiskMetrics;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Resilience4j-protected client for the cluster-internal FastAPI ML Serving microservice.
 *
 * <p>Only {@code risk-service} may invoke ML Serving. Strictly enforces:
 * <ul>
 *   <li>6-field frozen PaySim contract (no derived features sent)</li>
 *   <li>Fresh UUID {@code request_id} echoed back and validated</li>
 *   <li>400ms connect / 1000ms read timeout (configurable; retry included <= 1.5s budget per Plan V2.3 §17.4)</li>
 *   <li>1 retry strictly on connect errors or 5xx (never on read timeout or 4xx)</li>
 *   <li>Circuit breaker (window 20, 50% failure / slow > 1s, 10s open, 3 half-open calls)</li>
 *   <li>Bulkhead (max 25 concurrent calls, fail-fast to R2)</li>
 *   <li>Optional {@code X-Internal-Api-Key} header</li>
 * </ul>
 */
@Component
public class MlServingClient {

    private static final Logger log = LoggerFactory.getLogger(MlServingClient.class);
    private static final String SCHEMA_VERSION = "1.0";
    private static final Set<String> ALLOWED_VIZ_METHODS = Set.of("pca", "tsne", "umap");

    private final RestTemplate restTemplate;
    private final String mlUrl;
    private final String internalApiKey;
    private final long vizCacheTtlSeconds;
    private final CircuitBreaker circuitBreaker;
    private final Retry retry;
    private final Bulkhead bulkhead;
    private final RiskMetrics riskMetrics;

    private final Map<String, CachedViz> vizCache = new ConcurrentHashMap<>();

    private record CachedViz(JsonNode payload, Instant expiresAt) {
    }

    @Autowired
    public MlServingClient(
            @Value("${app.ml.url:http://localhost:8000}") String mlUrl,
            @Value("${app.ml.internal-api-key:}") String internalApiKey,
            @Value("${app.ml.connect-timeout-ms:400}") int connectTimeoutMs,
            @Value("${app.ml.read-timeout-ms:1000}") int readTimeoutMs,
            @Value("${app.ml.viz-cache-ttl-seconds:300}") long vizCacheTtlSeconds,
            @Value("${app.ml.resilience.sliding-window-size:20}") int slidingWindowSize,
            @Value("${app.ml.resilience.minimum-number-of-calls:20}") int minimumNumberOfCalls,
            @Value("${app.ml.resilience.failure-rate-threshold:50}") float failureRateThreshold,
            @Value("${app.ml.resilience.slow-call-rate-threshold:50}") float slowCallRateThreshold,
            @Value("${app.ml.resilience.slow-call-duration-ms:1000}") long slowCallDurationMs,
            @Value("${app.ml.resilience.wait-duration-in-open-state-seconds:10}") long waitDurationInOpenStateSeconds,
            @Value("${app.ml.resilience.permitted-calls-in-half-open-state:3}") int permittedHalfOpenCalls,
            @Value("${app.ml.resilience.retry-max-attempts:2}") int retryMaxAttempts,
            @Value("${app.ml.resilience.retry-wait-ms:50}") long retryWaitMs,
            @Value("${app.ml.resilience.bulkhead-max-concurrent-calls:25}") int bulkheadMaxConcurrentCalls,
            ObjectProvider<RiskMetrics> riskMetricsProvider,
            ObjectProvider<MeterRegistry> meterRegistryProvider) {
        this(
                createRestTemplate(connectTimeoutMs, readTimeoutMs),
                mlUrl,
                internalApiKey,
                vizCacheTtlSeconds,
                CircuitBreakerConfig.custom()
                        .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                        .slidingWindowSize(slidingWindowSize)
                        .minimumNumberOfCalls(minimumNumberOfCalls)
                        .failureRateThreshold(failureRateThreshold)
                        .slowCallRateThreshold(slowCallRateThreshold)
                        .slowCallDurationThreshold(Duration.ofMillis(slowCallDurationMs))
                        .waitDurationInOpenState(Duration.ofSeconds(waitDurationInOpenStateSeconds))
                        .permittedNumberOfCallsInHalfOpenState(permittedHalfOpenCalls)
                        .automaticTransitionFromOpenToHalfOpenEnabled(true)
                        .ignoreExceptions(MlResponseValidator.InvalidMlResponseException.class)
                        .build(),
                RetryConfig.custom()
                        .maxAttempts(Math.max(1, retryMaxAttempts))
                        .waitDuration(Duration.ofMillis(Math.max(0, retryWaitMs)))
                        .retryOnException(MlServingClient::isRetryableFailure)
                        .build(),
                BulkheadConfig.custom()
                        .maxConcurrentCalls(bulkheadMaxConcurrentCalls)
                        .maxWaitDuration(Duration.ZERO)
                        .build(),
                riskMetricsProvider != null ? riskMetricsProvider.getIfAvailable() : null,
                meterRegistryProvider != null ? meterRegistryProvider.getIfAvailable() : null
        );
    }

    public MlServingClient(RestTemplate restTemplate,
                           String mlUrl,
                           String internalApiKey,
                           long vizCacheTtlSeconds,
                           CircuitBreakerConfig cbConfig,
                           RetryConfig retryConfig,
                           BulkheadConfig bulkheadConfig,
                           RiskMetrics riskMetrics,
                           MeterRegistry meterRegistry) {
        this.restTemplate = restTemplate;
        this.mlUrl = mlUrl.endsWith("/") ? mlUrl.substring(0, mlUrl.length() - 1) : mlUrl;
        this.internalApiKey = internalApiKey != null ? internalApiKey.trim() : "";
        this.vizCacheTtlSeconds = vizCacheTtlSeconds;
        this.riskMetrics = riskMetrics;

        CircuitBreakerRegistry cbRegistry = CircuitBreakerRegistry.of(cbConfig);
        this.circuitBreaker = cbRegistry.circuitBreaker("ml-serving");
        this.retry = Retry.of("ml-serving", retryConfig);
        this.bulkhead = Bulkhead.of("ml-serving", bulkheadConfig);

        if (meterRegistry != null) {
            TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(cbRegistry).bindTo(meterRegistry);
        }
    }

    /**
     * Scores a single transfer against {@code POST {mlUrl}/predict}.
     * Throws an exception on any network/timeout/circuit-open/bulkhead-full/validation failure
     * so the caller applies Rule R2 cleanly.
     */
    public MlPredictResponse predict(DecisionRequest request) {
        UUID predictionRequestId = UUID.randomUUID();
        MlPredictRequest payload = new MlPredictRequest(
                SCHEMA_VERSION,
                predictionRequestId,
                new MlPredictRequest.TransactionFeatures(
                        request.type().trim().toUpperCase(),
                        request.amount(),
                        request.senderOldBalance(),
                        request.senderNewBalance(),
                        request.receiverOldBalance(),
                        request.receiverNewBalance()
                )
        );

        long startNanos = System.nanoTime();
        Supplier<MlPredictResponse> call = () -> invokePredictHttp(payload, predictionRequestId);
        // Decorate order: CircuitBreaker(Retry(Bulkhead(call)))
        // - CB short-circuits immediately when open without retrying
        // - Transient 5xx/connect blip retried once counts as 1 logical CB call
        // - Bulkhead enforces max concurrent in-flight HTTP calls
        Supplier<MlPredictResponse> bulkheadCall = Bulkhead.decorateSupplier(bulkhead, call);
        Supplier<MlPredictResponse> retryCall = Retry.decorateSupplier(retry, bulkheadCall);
        Supplier<MlPredictResponse> protectedCall = CircuitBreaker.decorateSupplier(circuitBreaker, retryCall);

        try {
            MlPredictResponse response = protectedCall.get();
            recordCall(startNanos, "success");
            return response;
        } catch (CallNotPermittedException ex) {
            recordCall(startNanos, "circuit_open");
            log.warn("ML circuit breaker is OPEN for transfer {}; falling back to R2", request.transferId());
            throw ex;
        } catch (BulkheadFullException ex) {
            recordCall(startNanos, "bulkhead_full");
            log.warn("ML bulkhead is FULL for transfer {}; falling back to R2", request.transferId());
            throw ex;
        } catch (MlResponseValidator.InvalidMlResponseException ex) {
            recordCall(startNanos, "invalid_response");
            log.warn("Invalid ML response for transfer {} (request_id={}): {}",
                    request.transferId(), predictionRequestId, ex.getMessage());
            throw ex;
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden ex) {
            recordCall(startNanos, "auth_error");
            log.error("ML Serving auth failure ({}) for transfer {}: check ML_INTERNAL_API_KEY configuration!",
                    ex.getStatusCode().value(), request.transferId());
            throw ex;
        } catch (ResourceAccessException ex) {
            boolean timeout = isReadTimeout(ex);
            recordCall(startNanos, timeout ? "timeout" : "error");
            log.warn("ML Serving {} for transfer {} (request_id={}): {}",
                    timeout ? "timed out" : "unreachable", request.transferId(), predictionRequestId, ex.getMessage());
            throw ex;
        } catch (Exception ex) {
            recordCall(startNanos, "error");
            log.warn("ML Serving error for transfer {} (request_id={}): {}",
                    request.transferId(), predictionRequestId, ex.getMessage());
            throw ex;
        }
    }

    public JsonNode getModelInfo() {
        String endpoint = mlUrl + "/model-info";
        try {
            ResponseEntity<JsonNode> response = restTemplate.exchange(
                    endpoint,
                    org.springframework.http.HttpMethod.GET,
                    new HttpEntity<>(buildHeaders(null)),
                    JsonNode.class
            );
            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                return response.getBody();
            }
            throw new BusinessException(ErrorCode.TEMPORARILY_UNAVAILABLE, "ML model-info returned empty response");
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Failed to fetch /model-info from ML Serving: {}", ex.getMessage());
            throw new BusinessException(ErrorCode.TEMPORARILY_UNAVAILABLE, "ML Serving model-info is temporarily unavailable");
        }
    }

    public JsonNode getVisualization(String method) {
        String normalized = method != null ? method.trim().toLowerCase() : "";
        if (!ALLOWED_VIZ_METHODS.contains(normalized)) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Unsupported visualization method '" + method + "'. Allowed: pca, tsne, umap");
        }

        CachedViz cached = vizCache.get(normalized);
        if (cached != null && Instant.now().isBefore(cached.expiresAt())) {
            return cached.payload();
        }

        String endpoint = mlUrl + "/viz/" + normalized;
        try {
            ResponseEntity<JsonNode> response = restTemplate.exchange(
                    endpoint,
                    org.springframework.http.HttpMethod.GET,
                    new HttpEntity<>(buildHeaders(null)),
                    JsonNode.class
            );
            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                JsonNode body = response.getBody();
                vizCache.put(normalized, new CachedViz(body, Instant.now().plusSeconds(vizCacheTtlSeconds)));
                return body;
            }
            throw new BusinessException(ErrorCode.TEMPORARILY_UNAVAILABLE, "ML viz returned empty response");
        } catch (HttpClientErrorException.NotFound ex) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "Visualization artifact not found for method: " + normalized);
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            log.warn("Failed to fetch /viz/{} from ML Serving: {}", normalized, ex.getMessage());
            throw new BusinessException(ErrorCode.TEMPORARILY_UNAVAILABLE, "ML visualization endpoint is temporarily unavailable");
        }
    }

    public String getCircuitBreakerState() {
        return circuitBreaker.getState().name();
    }

    private MlPredictResponse invokePredictHttp(MlPredictRequest payload, UUID predictionRequestId) {
        HttpHeaders headers = buildHeaders(predictionRequestId);
        HttpEntity<MlPredictRequest> entity = new HttpEntity<>(payload, headers);
        ResponseEntity<MlPredictResponse> response = restTemplate.postForEntity(
                mlUrl + "/predict", entity, MlPredictResponse.class
        );
        MlPredictResponse body = response.getBody();
        MlResponseValidator.validate(body, predictionRequestId);
        return body;
    }

    private HttpHeaders buildHeaders(UUID requestId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (requestId != null) {
            headers.set("X-Request-ID", requestId.toString());
        }
        String correlationId = CorrelationContext.getCorrelationId();
        if (correlationId != null && !correlationId.isBlank()) {
            headers.set("X-Correlation-Id", correlationId);
        }
        if (!internalApiKey.isEmpty()) {
            headers.set("X-Internal-Api-Key", internalApiKey);
        }
        return headers;
    }

    private void recordCall(long startNanos, String outcome) {
        if (riskMetrics != null) {
            riskMetrics.recordMlCall(Duration.ofNanos(System.nanoTime() - startNanos), outcome);
        }
    }

    static boolean isRetryableFailure(Throwable throwable) {
        if (throwable instanceof HttpServerErrorException) {
            return true;
        }
        if (throwable instanceof ResourceAccessException rae) {
            return !isReadTimeout(rae);
        }
        return false;
    }

    private static boolean isReadTimeout(Throwable throwable) {
        Throwable cur = throwable;
        while (cur != null) {
            if (cur instanceof SocketTimeoutException) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private static RestTemplate createRestTemplate(int connectTimeoutMs, int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        return new RestTemplate(factory);
    }
}
