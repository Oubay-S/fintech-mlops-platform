package com.fintech.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.gateway.config.GatewayProperties;
import com.fintech.gateway.filter.GatewayProblemWriter;
import com.fintech.gateway.filter.PerimeterWebFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class PerimeterWebFilterUnitTest {

    private PerimeterWebFilter newFilter() {
        GatewayProperties props = new GatewayProperties();
        props.setStripApiV1Prefix(true);
        return new PerimeterWebFilter(props, new GatewayProblemWriter(new ObjectMapper()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/internal",
            "/internal/customers/123",
            "/internal/auth/service-token",
            "/api/v1/internal",
            "/api/v1/internal/decisions",
            "/api/internal/events",
            "//internal/customers/123",
            "/auth/../internal/customers/123",
            "/%69nternal/decisions",
            "/%2569nternal/decisions",
            "/auth/%2e%2e/internal/decisions",
            "/INTERNAL/events"
    })
    @DisplayName("Blocks all /internal/** variants including prefix, double-slash, encoded, and traversal attempts")
    void testBlocksInternalPaths(String blockedPath) {
        PerimeterWebFilter filter = newFilter();
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("http://localhost" + blockedPath));
        AtomicReference<Boolean> chainCalled = new AtomicReference<>(false);
        WebFilterChain chain = ex -> {
            chainCalled.set(true);
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertThat(chainCalled.get()).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(exchange.getResponse().getHeaders().getFirst(GatewayProblemWriter.CORRELATION_ID_HEADER))
                .isNotBlank();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/auth/login",
            "/api/v1/transfers",
            "/customers/internal-note",
            "/internalized"
    })
    @DisplayName("Allows valid non-internal paths through")
    void testAllowsValidPaths(String allowedPath) {
        PerimeterWebFilter filter = newFilter();
        MockServerWebExchange exchange = MockServerWebExchange.from(MockServerHttpRequest.get(allowedPath));
        AtomicReference<Boolean> chainCalled = new AtomicReference<>(false);
        WebFilterChain chain = ex -> {
            chainCalled.set(true);
            return Mono.empty();
        };

        StepVerifier.create(filter.filter(exchange, chain)).verifyComplete();

        assertThat(chainCalled.get()).isTrue();
    }

    @Test
    @DisplayName("Strips spoofed identity headers, strips /api/v1 prefix, and sanitizes X-Correlation-Id")
    void testHeaderStrippingPrefixAndCorrelationId() {
        PerimeterWebFilter filter = newFilter();
        MockServerHttpRequest request = MockServerHttpRequest.post("/api/v1/transfers")
                .header("X-User-Id", "spoofed-id")
                .header("X-User-Role", "ADMIN")
                .header("X-User-Roles", "ADMIN,SERVICE")
                .header("X-Auth-User", "root")
                .header("X-Service-Id", "risk-service")
                .header("X-Internal-Api-Key", "leaked")
                .header("X-Correlation-Id", "bad\r\nheader")
                .header("Idempotency-Key", "11111111-1111-1111-1111-111111111111")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);
        AtomicReference<ServerWebExchange> forwarded = new AtomicReference<>();

        StepVerifier.create(filter.filter(exchange, ex -> {
            forwarded.set(ex);
            return Mono.empty();
        })).verifyComplete();

        ServerWebExchange out = forwarded.get();
        assertThat(out).isNotNull();
        assertThat(out.getRequest().getURI().getRawPath()).isEqualTo("/transfers");
        assertThat(out.getRequest().getHeaders().getFirst("X-User-Id")).isNull();
        assertThat(out.getRequest().getHeaders().getFirst("X-User-Role")).isNull();
        assertThat(out.getRequest().getHeaders().getFirst("X-User-Roles")).isNull();
        assertThat(out.getRequest().getHeaders().getFirst("X-Auth-User")).isNull();
        assertThat(out.getRequest().getHeaders().getFirst("X-Service-Id")).isNull();
        assertThat(out.getRequest().getHeaders().getFirst("X-Internal-Api-Key")).isNull();
        assertThat(out.getRequest().getHeaders().getFirst("Idempotency-Key"))
                .isEqualTo("11111111-1111-1111-1111-111111111111");

        String corrId = out.getRequest().getHeaders().getFirst(GatewayProblemWriter.CORRELATION_ID_HEADER);
        assertThat(corrId).isNotBlank().doesNotContain("\r").doesNotContain("\n");
        assertThat(exchange.getResponse().getHeaders().getFirst(GatewayProblemWriter.CORRELATION_ID_HEADER))
                .isEqualTo(corrId);
    }
}
