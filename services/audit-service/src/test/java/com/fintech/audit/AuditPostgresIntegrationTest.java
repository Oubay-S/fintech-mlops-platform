package com.fintech.audit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.audit.dto.AuditEventResponse;
import com.fintech.audit.dto.ChainVerificationResponse;
import com.fintech.audit.service.AuditService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@Testcontainers
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.schemas=audit",
        "spring.flyway.default-schema=audit",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "app.outbox.poller.fixed-delay-ms=600000"
})
class AuditPostgresIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("fintech_audit_test")
            .withUsername("test_user")
            .withPassword("test_pass");

    @DynamicPropertySource
    static void configureDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=audit");
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        public JwtDecoder jwtDecoder() {
            return mock(JwtDecoder.class);
        }
    }

    @Autowired
    private AuditService auditService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    @DisplayName("Flyway V1 immutability triggers block UPDATE/DELETE and concurrent appends keep one unbroken hash chain")
    void testImmutabilityTriggersAndConcurrentHashChain() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Optional<AuditEventResponse>>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    JsonNode envelope = objectMapper.valueToTree(Map.of(
                            "eventId", UUID.randomUUID().toString(),
                            "type", "transaction.transfer.completed",
                            "occurredAt", Instant.now().toString(),
                            "correlationId", "corr-" + idx,
                            "actor", Map.of("id", UUID.randomUUID().toString(), "role", "CUSTOMER"),
                            "resource", Map.of("type", "TRANSFER", "id", UUID.randomUUID().toString()),
                            "data", Map.of("amount", (idx + 1) + ".00")
                    ));
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return auditService.recordEvent(envelope);
                }));
            }

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (Future<Optional<AuditEventResponse>> f : futures) {
                assertThat(f.get(15, TimeUnit.SECONDS)).isPresent();
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        ChainVerificationResponse verification = auditService.verifyChain();
        assertThat(verification.valid()).isTrue();
        assertThat(verification.checkedEvents()).isEqualTo(threads);

        // Database triggers reject UPDATE and DELETE on audit_events
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE audit.audit_events SET action = 'TAMPERED'"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");

        assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM audit.audit_events"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("append-only");
    }
}
