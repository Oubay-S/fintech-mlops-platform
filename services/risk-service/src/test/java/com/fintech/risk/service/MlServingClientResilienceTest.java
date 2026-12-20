package com.fintech.risk.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.risk.dto.DecisionRequest;
import com.fintech.risk.dto.MlPredictResponse;
import com.fintech.risk.metrics.RiskMetrics;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.RetryConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MlServingClientResilienceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        CorrelationContext.clear();
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Sends exact 6-feature frozen contract, X-Internal-Api-Key, X-Request-ID, and X-Correlation-Id")
    void testFrozenContractRequestAndHeaders() throws IOException {
        AtomicReference<String> capturedBody = new AtomicReference<>();
        AtomicReference<String> capturedApiKey = new AtomicReference<>();
        AtomicReference<String> capturedCorrId = new AtomicReference<>();
        AtomicReference<String> capturedReqId = new AtomicReference<>();

        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/predict", exchange -> {
            capturedApiKey.set(exchange.getRequestHeaders().getFirst("X-Internal-Api-Key"));
            capturedCorrId.set(exchange.getRequestHeaders().getFirst("X-Correlation-Id"));
            capturedReqId.set(exchange.getRequestHeaders().getFirst("X-Request-ID"));
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedBody.set(reqBody);

            JsonNode reqJson = objectMapper.readTree(reqBody);
            String reqId = reqJson.path("request_id").asText();
            byte[] resp = validPredictJson(reqId, "[\"legit\"]", "ALLOW").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        CorrelationContext.setCorrelationId("corr-1234");
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MlServingClient client = buildClient(registry, "secret-internal-key", 4, 2, 500);

        MlPredictResponse resp = client.predict(sampleRequest());

        assertThat(capturedApiKey.get()).isEqualTo("secret-internal-key");
        assertThat(capturedCorrId.get()).isEqualTo("corr-1234");
        assertThat(resp.requestId().toString()).isEqualTo(capturedReqId.get());

        JsonNode bodyNode = objectMapper.readTree(capturedBody.get());
        assertThat(bodyNode.size()).isEqualTo(3);
        assertThat(bodyNode.get("schema_version").asText()).isEqualTo("1.0");
        assertThat(bodyNode.get("features").size()).isEqualTo(6);
        assertThat(bodyNode.get("features").get("amount").isNumber()).isTrue();
        assertThat(bodyNode.get("features").has("balance_drain_ratio")).isFalse();
        assertThat(registry.get("fintech_ml_call_seconds").tag("outcome", "success").timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("Retries once on transient 503 and succeeds on second attempt")
    void testRetryOnceOn5xx() throws IOException {
        AtomicInteger calls = new AtomicInteger(0);
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/predict", exchange -> {
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int attempt = calls.incrementAndGet();
            if (attempt == 1) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            String reqId = objectMapper.readTree(reqBody).path("request_id").asText();
            byte[] resp = validPredictJson(reqId, "[\"legit\"]", "ALLOW").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MlServingClient client = buildClient(registry, "", 4, 2, 500);

        MlPredictResponse resp = client.predict(sampleRequest());
        assertThat(calls.get()).isEqualTo(2);
        assertThat(resp.uncertainty().predictionSet()).containsExactly("legit");
    }

    @Test
    @DisplayName("Circuit breaker opens after repeated 503 failures and fails fast without calling HTTP")
    void testCircuitBreakerOpensOnDowntime() throws IOException {
        AtomicInteger calls = new AtomicInteger(0);
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/predict", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MlServingClient client = buildClient(registry, "", 4, 1, 500);

        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> client.predict(sampleRequest())).isInstanceOf(Exception.class);
        }
        assertThat(client.getCircuitBreakerState()).isEqualTo("OPEN");
        int callsWhenOpened = calls.get();

        assertThatThrownBy(() -> client.predict(sampleRequest()))
                .isInstanceOf(CallNotPermittedException.class);
        assertThat(calls.get()).isEqualTo(callsWhenOpened);
        assertThat(registry.get("fintech_ml_call_seconds").tag("outcome", "circuit_open").timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("Read timeout does NOT retry and records timeout outcome")
    void testReadTimeoutDoesNotRetry() throws IOException {
        AtomicInteger calls = new AtomicInteger(0);
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/predict", exchange -> {
            calls.incrementAndGet();
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MlServingClient client = buildClient(registry, "", 10, 2, 200);

        assertThatThrownBy(() -> client.predict(sampleRequest())).isInstanceOf(Exception.class);
        assertThat(calls.get()).isEqualTo(1);
        assertThat(registry.get("fintech_ml_call_seconds").tag("outcome", "timeout").timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("Mismatched request_id triggers InvalidMlResponseException and invalid_response metric")
    void testMismatchedRequestIdRejected() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/predict", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] resp = validPredictJson(UUID.randomUUID().toString(), "[\"legit\"]", "ALLOW")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MlServingClient client = buildClient(registry, "", 10, 2, 500);

        assertThatThrownBy(() -> client.predict(sampleRequest()))
                .isInstanceOf(MlResponseValidator.InvalidMlResponseException.class);
        assertThat(registry.get("fintech_ml_call_seconds").tag("outcome", "invalid_response").timer().count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("Visualization proxy caches valid method and rejects unsupported method")
    void testVizProxyCachingAndValidation() throws IOException {
        AtomicInteger calls = new AtomicInteger(0);
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/viz/umap", exchange -> {
            calls.incrementAndGet();
            byte[] resp = "{\"method\":\"umap\",\"n_points\":0,\"points\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        server.start();

        MlServingClient client = buildClient(new SimpleMeterRegistry(), "", 10, 1, 500);

        assertThat(client.getVisualization("umap").path("method").asText()).isEqualTo("umap");
        assertThat(client.getVisualization("UMAP").path("method").asText()).isEqualTo("umap");
        assertThat(calls.get()).isEqualTo(1);

        assertThatThrownBy(() -> client.getVisualization("invalid-method"))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.VALIDATION_FAILED);
    }

    private MlServingClient buildClient(SimpleMeterRegistry registry,
                                        String apiKey,
                                        int cbMinCalls,
                                        int retryAttempts,
                                        int readTimeoutMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(300);
        factory.setReadTimeout(readTimeoutMs);

        return new MlServingClient(
                new RestTemplate(factory),
                "http://localhost:" + server.getAddress().getPort(),
                apiKey,
                300,
                CircuitBreakerConfig.custom()
                        .slidingWindowSize(20)
                        .minimumNumberOfCalls(cbMinCalls)
                        .failureRateThreshold(50)
                        .waitDurationInOpenState(Duration.ofSeconds(10))
                        .permittedNumberOfCallsInHalfOpenState(3)
                        .ignoreExceptions(MlResponseValidator.InvalidMlResponseException.class)
                        .build(),
                RetryConfig.custom()
                        .maxAttempts(retryAttempts)
                        .waitDuration(Duration.ofMillis(10))
                        .retryOnException(MlServingClient::isRetryableFailure)
                        .build(),
                BulkheadConfig.custom()
                        .maxConcurrentCalls(25)
                        .maxWaitDuration(Duration.ZERO)
                        .build(),
                new RiskMetrics(registry),
                registry
        );
    }

    private static DecisionRequest sampleRequest() {
        return new DecisionRequest(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                new BigDecimal("1250.50"),
                "TRANSFER",
                new BigDecimal("5000.00"),
                new BigDecimal("3749.50"),
                new BigDecimal("100.00"),
                new BigDecimal("1350.50")
        );
    }

    private static String validPredictJson(String requestId, String predSetJson, String action) {
        return """
                {
                  "schema_version": "1.0",
                  "request_id": "%s",
                  "action": "%s",
                  "fraud_probability": 0.0012,
                  "uncertainty": {
                    "method": "mondrian_conformal",
                    "confidence_level": 0.99,
                    "prediction_set": %s,
                    "score": 0.01
                  },
                  "model": {
                    "name": "fraud-detector",
                    "version": "1",
                    "stage": "Production",
                    "alias": "production"
                  },
                  "explanations": [],
                  "inference_ms": 5.4
                }
                """.formatted(requestId, action, predSetJson);
    }
}
