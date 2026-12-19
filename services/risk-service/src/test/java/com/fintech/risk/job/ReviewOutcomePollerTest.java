package com.fintech.risk.job;

import com.fintech.platform.security.ServiceTokenProvider;
import com.fintech.risk.domain.ReviewOutcomeOutbox;
import com.fintech.risk.domain.ReviewResolution;
import com.fintech.risk.repository.ReviewOutcomeOutboxRepository;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.data.domain.Pageable;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ReviewOutcomePollerTest {

    @Mock
    private ReviewOutcomeOutboxRepository repository;

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Delivers review outcome to transaction-service with SERVICE bearer token and marks delivered")
    void testSuccessfulDelivery() throws IOException {
        UUID transferId = UUID.randomUUID();
        UUID caseId = UUID.randomUUID();
        AtomicReference<String> authHeader = new AtomicReference<>();
        AtomicReference<String> corrHeader = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();

        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/internal/transfers/" + transferId + "/review-outcome", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            corrHeader.set(exchange.getRequestHeaders().getFirst("X-Correlation-Id"));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();

        ServiceTokenProvider tokenProvider = mock(ServiceTokenProvider.class);
        when(tokenProvider.getServiceToken()).thenReturn("service-jwt-abc");
        StaticListableBeanFactory bf = new StaticListableBeanFactory();
        bf.addBean("serviceTokenProvider", tokenProvider);

        ReviewOutcomeOutbox row = new ReviewOutcomeOutbox(
                UUID.randomUUID(), transferId, caseId, ReviewResolution.APPROVE, "corr-999"
        );
        when(repository.findDuePendingOutcomes(any(java.time.Instant.class), any(Pageable.class))).thenReturn(List.of(row));

        ReviewOutcomePoller poller = new ReviewOutcomePoller(
                repository,
                new RestTemplate(),
                "http://localhost:" + server.getAddress().getPort(),
                bf.getBeanProvider(ServiceTokenProvider.class),
                new SimpleMeterRegistry()
        );

        poller.pollAndDeliver();

        assertThat(authHeader.get()).isEqualTo("Bearer service-jwt-abc");
        assertThat(corrHeader.get()).isEqualTo("corr-999");
        assertThat(body.get()).contains("\"outcome\":\"APPROVE\"").contains(caseId.toString());
        assertThat(row.getDeliveredAt()).isNotNull();
        assertThat(row.getAttempts()).isZero();
        verify(repository).saveAll(List.of(row));
    }

    @Test
    @DisplayName("Increments attempts and failure metric when transaction-service returns 500")
    void testFailedDeliveryRetries() throws IOException {
        UUID transferId = UUID.randomUUID();
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/internal/transfers/" + transferId + "/review-outcome", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();

        ReviewOutcomeOutbox row = new ReviewOutcomeOutbox(
                UUID.randomUUID(), transferId, UUID.randomUUID(), ReviewResolution.REJECT, null
        );
        when(repository.findDuePendingOutcomes(any(java.time.Instant.class), any(Pageable.class))).thenReturn(List.of(row));

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ReviewOutcomePoller poller = new ReviewOutcomePoller(
                repository,
                new RestTemplate(),
                "http://localhost:" + server.getAddress().getPort(),
                new StaticListableBeanFactory().getBeanProvider(ServiceTokenProvider.class),
                registry
        );

        poller.pollAndDeliver();

        assertThat(row.getDeliveredAt()).isNull();
        assertThat(row.getAttempts()).isEqualTo(1);
        assertThat(row.getNextAttemptAt()).isAfter(row.getCreatedAt());
        assertThat(registry.get("fintech_outbox_delivery_failures_total")
                .tag("target", "http_review_outcome").counter().count()).isEqualTo(1.0);
    }
}
