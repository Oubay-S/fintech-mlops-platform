package com.fintech.transaction.service;

import com.fintech.platform.security.ServiceTokenProvider;
import com.fintech.transaction.dto.DecisionRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.metrics.TransactionMetrics;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.web.client.RestTemplateBuilder;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RiskClientTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Attaches Authorization Bearer token from ServiceTokenProvider when calling risk-service")
    void testAttachesServiceBearerToken() throws IOException {
        AtomicReference<String> capturedAuth = new AtomicReference<>();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/internal/decisions", exchange -> {
            capturedAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String body = "{\"decision\":\"APPROVED\",\"reasonCode\":null,\"degraded\":false,\"decisionId\":\""
                    + UUID.randomUUID() + "\"}";
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(bytes);
            }
        });
        server.start();

        ServiceTokenProvider tokenProvider = mock(ServiceTokenProvider.class);
        when(tokenProvider.getServiceToken()).thenReturn("mock-service-jwt");

        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("serviceTokenProvider", tokenProvider);

        RiskClient client = new RiskClient(
                new RestTemplateBuilder(),
                "http://localhost:" + server.getAddress().getPort(),
                beanFactory.getBeanProvider(ServiceTokenProvider.class),
                beanFactory.getBeanProvider(TransactionMetrics.class)
        );

        DecisionResponse response = client.evaluateTransfer(sampleRequest());

        assertThat(capturedAuth.get()).isEqualTo("Bearer mock-service-jwt");
        assertThat(response.decision()).isEqualTo("APPROVED");
        assertThat(response.degraded()).isFalse();
    }

    @Test
    @DisplayName("Increments fintech_risk_auth_failures_total and falls back safely on 401 from risk-service")
    void testUnauthorizedIncrementsMetricAndFallsBack() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/internal/decisions", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        server.start();

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        TransactionMetrics metrics = new TransactionMetrics(meterRegistry);
        ServiceTokenProvider tokenProvider = mock(ServiceTokenProvider.class);
        when(tokenProvider.getServiceToken()).thenReturn("bad-jwt");

        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("serviceTokenProvider", tokenProvider);
        beanFactory.addBean("transactionMetrics", metrics);

        RiskClient client = new RiskClient(
                new RestTemplateBuilder(),
                "http://localhost:" + server.getAddress().getPort(),
                beanFactory.getBeanProvider(ServiceTokenProvider.class),
                beanFactory.getBeanProvider(TransactionMetrics.class)
        );

        DecisionResponse response = client.evaluateTransfer(sampleRequest());

        assertThat(response.decision()).isEqualTo("PENDING_REVIEW");
        assertThat(response.reasonCode()).isEqualTo("SERVICE_DEGRADED");
        assertThat(response.degraded()).isTrue();
        assertThat(meterRegistry.get("fintech_risk_auth_failures_total").tag("status", "401").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("Returns REJECTED/SYSTEM_ERROR and increments fintech_risk_backpressure_total on 503 with Retry-After")
    void testServiceUnavailableReleasesHold() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/internal/decisions", exchange -> {
            exchange.getResponseHeaders().add("Retry-After", "30");
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();

        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        TransactionMetrics metrics = new TransactionMetrics(meterRegistry);
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("transactionMetrics", metrics);

        RiskClient client = new RiskClient(
                new RestTemplateBuilder(),
                "http://localhost:" + server.getAddress().getPort(),
                beanFactory.getBeanProvider(ServiceTokenProvider.class),
                beanFactory.getBeanProvider(TransactionMetrics.class)
        );

        DecisionResponse response = client.evaluateTransfer(sampleRequest());

        assertThat(response.decision()).isEqualTo("REJECTED");
        assertThat(response.reasonCode()).isEqualTo("SYSTEM_ERROR");
        assertThat(response.degraded()).isTrue();
        assertThat(meterRegistry.get("fintech_risk_backpressure_total").counter().count()).isEqualTo(1.0);
    }

    private DecisionRequest sampleRequest() {
        return new DecisionRequest(
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                new BigDecimal("100.00"),
                "TRANSFER",
                new BigDecimal("500.00"),
                new BigDecimal("400.00"),
                new BigDecimal("200.00"),
                new BigDecimal("300.00")
        );
    }
}
