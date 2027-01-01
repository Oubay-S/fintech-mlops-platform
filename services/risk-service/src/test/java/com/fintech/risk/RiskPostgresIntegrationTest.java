package com.fintech.risk;

import com.fintech.risk.domain.Decision;
import com.fintech.risk.domain.ReviewCase;
import com.fintech.risk.domain.ReviewCaseStatus;
import com.fintech.risk.domain.ReviewResolution;
import com.fintech.risk.domain.RiskDecisionType;
import com.fintech.risk.dto.DecisionRequest;
import com.fintech.risk.dto.DecisionResponse;
import com.fintech.risk.dto.MlPredictResponse;
import com.fintech.risk.job.ClaimExpiryJob;
import com.fintech.risk.job.ReviewCaseExpiryJob;
import com.fintech.risk.repository.DecisionRepository;
import com.fintech.risk.repository.ReviewCaseRepository;
import com.fintech.risk.repository.ReviewOutcomeOutboxRepository;
import com.fintech.risk.service.DecisionService;
import com.fintech.risk.service.DecisionTxService;
import com.fintech.risk.service.EvidenceEnrichmentClient;
import com.fintech.risk.service.MlServingClient;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Testcontainers
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.schemas=risk",
        "spring.flyway.default-schema=risk",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "app.security.service-token.enabled=false",
        "app.risk.review.expiry-check-ms=600000",
        "app.risk.review.claim-expiry-check-ms=600000",
        "app.risk.review.outcome-poller-ms=600000"
})
class RiskPostgresIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("fintech_risk_test")
            .withUsername("test_user")
            .withPassword("test_pass");

    @DynamicPropertySource
    static void configureDatasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=risk");
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    }

    @TestConfiguration
    static class TestSecurityConfig {
        @Bean
        public JwtDecoder jwtDecoder() {
            return mock(JwtDecoder.class);
        }
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DecisionService decisionService;

    @Autowired
    private DecisionTxService decisionTxService;

    @Autowired
    private DecisionRepository decisionRepository;

    @Autowired
    private ReviewCaseRepository reviewCaseRepository;

    @Autowired
    private ReviewOutcomeOutboxRepository reviewOutcomeOutboxRepository;

    @Autowired
    private ReviewCaseExpiryJob reviewCaseExpiryJob;

    @Autowired
    private ClaimExpiryJob claimExpiryJob;

    @MockitoBean
    private MlServingClient mlServingClient;

    @MockitoBean
    private EvidenceEnrichmentClient enrichmentClient;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE TABLE risk.case_access_log, risk.review_outcome_outbox, "
                + "risk.review_cases, risk.decisions, risk.outbox CASCADE");
        when(enrichmentClient.buildBaseSnapshot(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new EvidenceEnrichmentClient.SnapshotResult("{\"transfer\":{}}", true));
    }

    @Test
    @DisplayName("Flyway V1 schema enforces CHECK (amount > 0) and idempotent concurrent decisions")
    void testSchemaAndConcurrentDecisionIdempotency() throws Exception {
        // Invalid amount <= 0 rejected by DB CHECK constraint
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO risk.decisions (id, subject_type, subject_id, sender_id, receiver_id, amount, "
                        + "transfer_type, features_json, decision, policy_version) "
                        + "VALUES (?, 'TRANSFER', ?, ?, ?, 0.00, 'TRANSFER', '{}', 'APPROVED', 'v2.3')",
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);

        when(mlServingClient.predict(any())).thenReturn(new MlPredictResponse(
                "1.0", UUID.randomUUID(), "HUMAN_REVIEW", 0.45,
                new MlPredictResponse.UncertaintyEstimate("mondrian_conformal", 0.99, List.of("legit", "fraud"), 0.99),
                new MlPredictResponse.ModelRef("fraud-detector", "1", "Production", "production"),
                List.of(), 7.0
        ));

        UUID transferId = UUID.randomUUID();
        DecisionRequest req = new DecisionRequest(
                transferId, UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("5000.00"), "TRANSFER",
                new BigDecimal("50000.00"), new BigDecimal("45000.00"),
                new BigDecimal("0.00"), new BigDecimal("5000.00")
        );

        ExecutorService pool = Executors.newFixedThreadPool(6);
        CountDownLatch ready = new CountDownLatch(6);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<DecisionResponse>> futures = java.util.stream.IntStream.range(0, 6)
                    .mapToObj(i -> pool.submit(() -> {
                        ready.countDown();
                        start.await(5, TimeUnit.SECONDS);
                        return decisionService.evaluate(req);
                    }))
                    .toList();

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            UUID firstDecisionId = futures.get(0).get(15, TimeUnit.SECONDS).decisionId();
            for (Future<DecisionResponse> f : futures) {
                DecisionResponse resp = f.get(15, TimeUnit.SECONDS);
                assertThat(resp.decisionId()).isEqualTo(firstDecisionId);
                assertThat(resp.decision()).isEqualTo("PENDING_REVIEW");
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(5, TimeUnit.SECONDS);
        }

        assertThat(decisionRepository.count()).isEqualTo(1L);
        assertThat(reviewCaseRepository.count()).isEqualTo(1L);
    }

    @Test
    @DisplayName("Expiry jobs expire overdue cases (REJECT_EXPIRED outbox) and reopen stale claims using SKIP LOCKED")
    void testExpiryAndClaimReopenJobs() {
        Decision d1 = new Decision();
        d1.setId(UUID.randomUUID());
        d1.setSubjectId(UUID.randomUUID());
        d1.setSenderId(UUID.randomUUID());
        d1.setReceiverId(UUID.randomUUID());
        d1.setAmount(new BigDecimal("250.00"));
        d1.setTransferType("TRANSFER");
        d1.setFeaturesJson("{}");
        d1.setDecision(RiskDecisionType.PENDING_REVIEW);
        d1.setPolicyVersion("v2.3");
        d1 = decisionRepository.saveAndFlush(d1);

        ReviewCase overdue = new ReviewCase();
        overdue.setId(UUID.randomUUID());
        overdue.setDecision(d1);
        overdue.setTransferId(d1.getSubjectId());
        overdue.setSenderId(d1.getSenderId());
        overdue.setReceiverId(d1.getReceiverId());
        overdue.setAmount(d1.getAmount());
        overdue.setTransferType("TRANSFER");
        overdue.setStatus(ReviewCaseStatus.OPEN);
        overdue.setPriority(500);
        overdue.setSnapshotJson("{}");
        overdue.setDeadline(Instant.now().minus(1, ChronoUnit.MINUTES));
        reviewCaseRepository.saveAndFlush(overdue);

        Decision d2 = new Decision();
        d2.setId(UUID.randomUUID());
        d2.setSubjectId(UUID.randomUUID());
        d2.setSenderId(UUID.randomUUID());
        d2.setReceiverId(UUID.randomUUID());
        d2.setAmount(new BigDecimal("350.00"));
        d2.setTransferType("TRANSFER");
        d2.setFeaturesJson("{}");
        d2.setDecision(RiskDecisionType.PENDING_REVIEW);
        d2.setPolicyVersion("v2.3");
        d2 = decisionRepository.saveAndFlush(d2);

        ReviewCase staleClaim = new ReviewCase();
        staleClaim.setId(UUID.randomUUID());
        staleClaim.setDecision(d2);
        staleClaim.setTransferId(d2.getSubjectId());
        staleClaim.setSenderId(d2.getSenderId());
        staleClaim.setReceiverId(d2.getReceiverId());
        staleClaim.setAmount(d2.getAmount());
        staleClaim.setTransferType("TRANSFER");
        staleClaim.setStatus(ReviewCaseStatus.CLAIMED);
        staleClaim.setClaimedBy(UUID.randomUUID());
        staleClaim.setClaimedAt(Instant.now().minus(20, ChronoUnit.MINUTES));
        staleClaim.setPriority(400);
        staleClaim.setSnapshotJson("{}");
        staleClaim.setDeadline(Instant.now().plus(2, ChronoUnit.HOURS));
        reviewCaseRepository.saveAndFlush(staleClaim);

        reviewCaseExpiryJob.expireOverdueCases();
        claimExpiryJob.reopenExpiredClaims();

        ReviewCase reloadedOverdue = reviewCaseRepository.findById(overdue.getId()).orElseThrow();
        assertThat(reloadedOverdue.getStatus()).isEqualTo(ReviewCaseStatus.EXPIRED);
        assertThat(reloadedOverdue.getResolution()).isEqualTo(ReviewResolution.REJECT_EXPIRED);
        assertThat(reviewOutcomeOutboxRepository.countByDeliveredAtIsNull()).isEqualTo(1L);

        ReviewCase reloadedClaim = reviewCaseRepository.findById(staleClaim.getId()).orElseThrow();
        assertThat(reloadedClaim.getStatus()).isEqualTo(ReviewCaseStatus.OPEN);
        assertThat(reloadedClaim.getClaimedBy()).isNull();
        assertThat(reloadedClaim.getClaimedAt()).isNull();
    }

    @Test
    @DisplayName("PostgreSQL advisory lock enforces max-open atomically under concurrent PENDING_REVIEW requests")
    void testConcurrentMaxOpenCapEnforcedAtomically() throws Exception {
        ReflectionTestUtils.setField(decisionService, "maxOpenCases", 2L);
        ReflectionTestUtils.setField(decisionTxService, "maxOpenCases", 2L);

        when(mlServingClient.predict(any())).thenReturn(new MlPredictResponse(
                "1.0", UUID.randomUUID(), "HUMAN_REVIEW", 0.45,
                new MlPredictResponse.UncertaintyEstimate("mondrian_conformal", 0.99, List.of("legit", "fraud"), 0.85),
                new MlPredictResponse.ModelRef("fraud-detector", "1", "Production", "production"),
                List.of(), 5.0
        ));

        int totalThreads = 6;
        ExecutorService pool = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch ready = new CountDownLatch(totalThreads);
        CountDownLatch start = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger rejected = new java.util.concurrent.atomic.AtomicInteger();

        try {
            List<Future<Void>> futures = java.util.stream.IntStream.range(0, totalThreads)
                    .mapToObj(i -> pool.<Void>submit(() -> {
                        DecisionRequest req = new DecisionRequest(
                                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                                new BigDecimal("500.00"), "TRANSFER",
                                new BigDecimal("10000.00"), new BigDecimal("9500.00"),
                                new BigDecimal("100.00"), new BigDecimal("600.00")
                        );
                        ready.countDown();
                        try {
                            start.await(5, TimeUnit.SECONDS);
                            DecisionResponse resp = decisionService.evaluate(req);
                            if ("PENDING_REVIEW".equals(resp.decision())) {
                                accepted.incrementAndGet();
                            }
                        } catch (DecisionService.ReviewQueueFullException ex) {
                            rejected.incrementAndGet();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                        return null;
                    }))
                    .toList();

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdown();
            pool.awaitTermination(5, TimeUnit.SECONDS);
            ReflectionTestUtils.setField(decisionService, "maxOpenCases", 500L);
            ReflectionTestUtils.setField(decisionTxService, "maxOpenCases", 500L);
        }

        assertThat(accepted.get()).isEqualTo(2);
        assertThat(rejected.get()).isEqualTo(4);
        assertThat(reviewCaseRepository.count()).isEqualTo(2L);
        assertThat(decisionRepository.count()).isEqualTo(2L);
    }
}
