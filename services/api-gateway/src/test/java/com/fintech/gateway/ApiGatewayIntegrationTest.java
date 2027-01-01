package com.fintech.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability
@ActiveProfiles("test")
class ApiGatewayIntegrationTest {

    private static final Map<String, HttpServer> STUBS = new ConcurrentHashMap<>();
    private static final List<RecordedCall> CALLS = new CopyOnWriteArrayList<>();

    private record RecordedCall(String service, String method, String path, Map<String, String> headers) {
    }

    @DynamicPropertySource
    static void registerStubRoutes(DynamicPropertyRegistry registry) {
        registry.add("APP_AUTH_URL", () -> startStub("auth-service"));
        registry.add("APP_CUSTOMER_URL", () -> startStub("customer-service"));
        registry.add("APP_TRANSACTION_URL", () -> startStub("transaction-service"));
        registry.add("APP_RISK_URL", () -> startStub("risk-service"));
        registry.add("APP_NOTIFICATION_URL", () -> startStub("notification-service"));
        registry.add("APP_AUDIT_URL", () -> startStub("audit-service"));
    }

    private static String startStub(String serviceName) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> handleStub(serviceName, exchange));
            server.start();
            STUBS.put(serviceName, server);
            return "http://127.0.0.1:" + server.getAddress().getPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void handleStub(String serviceName, HttpExchange exchange) throws IOException {
        Map<String, String> captured = new ConcurrentHashMap<>();
        exchange.getRequestHeaders().forEach((k, v) -> {
            if (!v.isEmpty()) {
                captured.put(k.toLowerCase(), v.get(0));
            }
        });
        CALLS.add(new RecordedCall(serviceName, exchange.getRequestMethod(), exchange.getRequestURI().toString(), captured));
        byte[] body = ("{\"service\":\"" + serviceName + "\",\"path\":\"" + exchange.getRequestURI().getPath() + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(body);
        }
    }

    @AfterAll
    static void stopStubs() {
        STUBS.values().forEach(s -> s.stop(0));
    }

    @TestConfiguration
    static class TestSecurityConfig {
        @Bean
        @Primary
        ReactiveJwtDecoder testReactiveJwtDecoder() {
            return token -> {
                if ("token-alice".equals(token)) {
                    return Mono.just(buildJwt("alice-uuid", "CUSTOMER"));
                }
                if ("token-bob".equals(token)) {
                    return Mono.just(buildJwt("bob-uuid", "CUSTOMER"));
                }
                if ("token-admin".equals(token)) {
                    return Mono.just(buildJwt("admin-uuid", "ADMIN"));
                }
                return Mono.error(new BadJwtException("Invalid test token"));
            };
        }

        private Jwt buildJwt(String subject, String role) {
            return Jwt.withTokenValue("mock-" + subject)
                    .header("alg", "RS256")
                    .subject(subject)
                    .claim("roles", List.of(role))
                    .issuedAt(Instant.now())
                    .expiresAt(Instant.now().plusSeconds(300))
                    .build();
        }
    }

    @Autowired
    private WebTestClient webTestClient;

    @BeforeEach
    void clearCalls() {
        CALLS.clear();
    }

    @Test
    @DisplayName("Routes all 6 services via both unprefixed and /api/v1 paths, stripping spoofed headers and propagating correlation ID")
    void testAllRoutesAndHeaderSanitization() {
        // Public routes without JWT
        webTestClient.get().uri("/.well-known/jwks.json")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().exists("X-Correlation-Id")
                .expectBody().jsonPath("$.service").isEqualTo("auth-service");

        webTestClient.post().uri("/api/v1/auth/refresh")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.service").isEqualTo("auth-service")
                .jsonPath("$.path").isEqualTo("/auth/refresh");

        // Protected routes with JWT (covering all 6 target services)
        assertRouted("/api/v1/admin/users", "auth-service", "/admin/users", "token-admin");
        assertRouted("/api/v1/customers/me", "customer-service", "/customers/me", "token-alice");
        assertRouted("/transfers", "transaction-service", "/transfers", "token-alice");
        assertRouted("/api/v1/wallet/ledger", "transaction-service", "/wallet/ledger", "token-alice");
        assertRouted("/api/v1/risk/cases", "risk-service", "/risk/cases", "token-admin");
        assertRouted("/api/v1/notifications", "notification-service", "/notifications", "token-alice");
        assertRouted("/api/v1/audit", "audit-service", "/audit", "token-admin");

        // Verify header sanitization & correlation ID propagation on downstream stub call
        CALLS.clear();
        webTestClient.get().uri("/api/v1/transfers")
                .header("Authorization", "Bearer token-alice")
                .header("X-Correlation-Id", "corr-e2e-123")
                .header("X-User-Id", "evil-spoof")
                .header("X-User-Roles", "ADMIN")
                .header("X-Internal-Api-Key", "bad-key")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Correlation-Id", "corr-e2e-123");

        assertThat(CALLS).hasSize(1);
        RecordedCall call = CALLS.get(0);
        assertThat(call.service()).isEqualTo("transaction-service");
        assertThat(call.path()).isEqualTo("/transfers");
        assertThat(call.headers()).containsEntry("x-correlation-id", "corr-e2e-123");
        assertThat(call.headers()).doesNotContainKeys("x-user-id", "x-user-roles", "x-internal-api-key");
    }

    @Test
    @DisplayName("Blocks /internal/** and unauthenticated protected routes with RFC 7807 JSON")
    void testInternalBlockedAndAuthEnforced() {
        for (String path : List.of("/internal/decisions", "/api/v1/internal/customers/1", "/auth/../internal/events")) {
            webTestClient.get().uri(path)
                    .header("Authorization", "Bearer token-admin")
                    .exchange()
                    .expectStatus().isForbidden()
                    .expectHeader().exists("X-Correlation-Id")
                    .expectBody()
                    .jsonPath("$.code").isEqualTo("FORBIDDEN");
        }
        assertThat(CALLS).isEmpty();

        webTestClient.get().uri("/api/v1/transfers")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectHeader().exists("X-Correlation-Id")
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHENTICATED");

        webTestClient.get().uri("/api/v1/transfers")
                .header("Authorization", "Bearer invalid-token")
                .exchange()
                .expectStatus().isUnauthorized()
                .expectBody()
                .jsonPath("$.code").isEqualTo("UNAUTHENTICATED");
    }

    @Test
    @DisplayName("Bucket4j rate limits POST /auth/login per IP and POST /customers/lookup per user")
    void testRateLimiting() {
        // POST /auth/login: 5 req/min per IP -> 6th returns 429
        for (int i = 0; i < 5; i++) {
            webTestClient.post().uri("/api/v1/auth/login")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"identifier\":\"alice\",\"password\":\"secret\"}")
                    .exchange()
                    .expectStatus().isOk();
        }
        webTestClient.post().uri("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"identifier\":\"alice\",\"password\":\"secret\"}")
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectHeader().exists("Retry-After")
                .expectHeader().exists("X-Correlation-Id")
                .expectBody()
                .jsonPath("$.code").isEqualTo("RATE_LIMITED");

        // POST /customers/lookup: 10 req/min per user -> Alice's 11th returns 429, Bob still succeeds
        for (int i = 0; i < 10; i++) {
            webTestClient.post().uri("/api/v1/customers/lookup")
                    .header("Authorization", "Bearer token-alice")
                    .contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"identifier\":\"bob\"}")
                    .exchange()
                    .expectStatus().isOk();
        }
        webTestClient.post().uri("/api/v1/customers/lookup")
                .header("Authorization", "Bearer token-alice")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"identifier\":\"bob\"}")
                .exchange()
                .expectStatus().isEqualTo(429)
                .expectBody()
                .jsonPath("$.code").isEqualTo("RATE_LIMITED");

        webTestClient.post().uri("/api/v1/customers/lookup")
                .header("Authorization", "Bearer token-bob")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"identifier\":\"alice\"}")
                .exchange()
                .expectStatus().isOk();

        // Actuator probes + Prometheus metric
        webTestClient.get().uri("/actuator/health/liveness").exchange().expectStatus().isOk();
        webTestClient.get().uri("/actuator/health/readiness").exchange().expectStatus().isOk();
        webTestClient.get().uri("/actuator/prometheus")
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .value(body -> assertThat(body).contains("fintech_gateway_rate_limited_total"));
    }

    private void assertRouted(String requestPath, String expectedService, String expectedDownstreamPath, String token) {
        webTestClient.get().uri(requestPath)
                .header("Authorization", "Bearer " + token)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().exists("X-Correlation-Id")
                .expectBody()
                .jsonPath("$.service").isEqualTo(expectedService)
                .jsonPath("$.path").isEqualTo(expectedDownstreamPath);
    }
}
