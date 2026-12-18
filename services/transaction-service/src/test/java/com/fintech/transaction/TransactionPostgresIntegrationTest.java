package com.fintech.transaction;

import com.fintech.transaction.domain.AccountKind;
import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.domain.LedgerEntry;
import com.fintech.transaction.domain.LedgerEntryType;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.domain.TransferType;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.dto.CreatePaymentRequest;
import com.fintech.transaction.dto.CreateTransferRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.dto.LedgerVerificationResponse;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.repository.LedgerEntryRepository;
import com.fintech.transaction.repository.WalletRepository;
import com.fintech.transaction.service.PaymentRequestService;
import com.fintech.transaction.service.RiskClient;
import com.fintech.transaction.service.TransferService;
import com.fintech.transaction.service.WalletService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.ArrayList;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@Testcontainers
@SpringBootTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.flyway.enabled=true",
        "spring.flyway.schemas=transaction",
        "spring.flyway.default-schema=transaction",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "management.endpoints.web.exposure.include=health,info,metrics,prometheus",
        "app.security.service-token.enabled=false"
})
@AutoConfigureMockMvc
@AutoConfigureObservability
class TransactionPostgresIntegrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("fintech_test")
            .withUsername("test_user")
            .withPassword("test_pass");

    @DynamicPropertySource
    static void registerDataSourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> postgres.getJdbcUrl() + "&currentSchema=transaction");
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
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private WalletRepository walletRepository;

    @Autowired
    private LedgerEntryRepository ledgerEntryRepository;

    @Autowired
    private TransferService transferService;

    @Autowired
    private PaymentRequestService paymentRequestService;

    @Autowired
    private WalletService walletService;

    @MockitoBean
    private RiskClient riskClient;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("TRUNCATE TABLE transaction.ledger_entries, transaction.payment_requests, "
                + "transaction.transfers, transaction.idempotency_keys, transaction.outbox, transaction.wallets CASCADE");
        when(riskClient.evaluateTransfer(any())).thenAnswer(inv ->
                new DecisionResponse("APPROVED", null, false, UUID.randomUUID()));
    }

    @Test
    @DisplayName("Flyway V1+V2 CHECK constraints enforce non-negative wallet balances, valid holds, and positive amounts")
    void testCheckConstraintsRejectInvalidRows() {
        UUID walletId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO transaction.wallets (id, user_id, balance, held_amount, owner_status, owner_kind, owner_display_name) "
                        + "VALUES (?, ?, 100.00, 0.00, 'ACTIVE', 'PERSONAL', 'Alice')",
                walletId, userId
        );

        // Negative balance rejected
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE transaction.wallets SET balance = -1.00 WHERE id = ?", walletId))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Negative held_amount rejected
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE transaction.wallets SET held_amount = -0.01 WHERE id = ?", walletId))
                .isInstanceOf(DataIntegrityViolationException.class);

        // held_amount > balance rejected
        assertThatThrownBy(() -> jdbcTemplate.update(
                "UPDATE transaction.wallets SET held_amount = 100.01 WHERE id = ?", walletId))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Zero transfer amount rejected
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO transaction.transfers (id, sender_id, receiver_id, amount, type, status) "
                        + "VALUES (?, ?, ?, 0.00, 'TRANSFER', 'PROCESSING')",
                UUID.randomUUID(), userId, UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Negative ledger entry amount rejected
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO transaction.ledger_entries (id, wallet_id, type, amount, balance_after, held_after) "
                        + "VALUES (?, ?, 'TOPUP', -10.00, 90.00, 0.00)",
                UUID.randomUUID(), walletId))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Zero payment request amount rejected
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO transaction.payment_requests (id, requester_id, payer_id, amount, status, expires_at) "
                        + "VALUES (?, ?, ?, 0.00, 'PENDING', NOW() + interval '2 minutes')",
                UUID.randomUUID(), userId, UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("50 parallel transfers across 3 wallets complete deadlock-free with VALID ledger invariants")
    void testFiftyConcurrentTransfersAcrossThreeWallets() throws Exception {
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        UUID u3 = UUID.randomUUID();

        seedWalletWithTopup(u1, "Alice", new BigDecimal("10000.00"));
        seedWalletWithTopup(u2, "Bob", new BigDecimal("10000.00"));
        seedWalletWithTopup(u3, "Carol", new BigDecimal("10000.00"));

        UUID[][] pairs = {
                {u1, u2}, {u2, u1},
                {u2, u3}, {u3, u2},
                {u3, u1}, {u1, u3}
        };

        int transferCount = 50;
        int workers = 12;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<TransferResponse>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < transferCount; i++) {
                final UUID[] pair = pairs[i % pairs.length];
                final BigDecimal amount = new BigDecimal("10.00");
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    start.await(10, TimeUnit.SECONDS);
                    return transferService.createTransfer(
                            pair[0], new CreateTransferRequest(pair[1], amount, TransferType.TRANSFER)
                    );
                }));
            }

            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            for (Future<TransferResponse> future : futures) {
                TransferResponse resp = future.get(30, TimeUnit.SECONDS);
                assertThat(resp.status().name()).isEqualTo("COMPLETED");
            }
        } finally {
            executor.shutdown();
            executor.awaitTermination(10, TimeUnit.SECONDS);
        }

        // All wallets retain non-negative balance and zero remaining hold
        List<Wallet> wallets = walletRepository.findAll();
        assertThat(wallets).hasSize(3);
        for (Wallet w : wallets) {
            assertThat(w.getBalance()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(w.getHeldAmount()).isEqualByComparingTo(BigDecimal.ZERO);
        }

        // Invariants I1, I2, I3 hold strictly on real PostgreSQL
        LedgerVerificationResponse verification = walletService.verifyLedger();
        assertThat(verification.status()).isEqualTo("VALID");
        assertThat(verification.totalBalances()).isEqualByComparingTo("30000.00");
        assertThat(verification.totalTopups()).isEqualByComparingTo("30000.00");
        assertThat(verification.violations()).isEmpty();

        // Also trigger a payment request transition and assert Prometheus exposes the binding fintech_* contract
        var pr = paymentRequestService.createPaymentRequest(
                u1, new CreatePaymentRequest(u2, new BigDecimal("25.00"), "Metrics check")
        );
        assertThat(pr.status()).isEqualTo(PaymentRequestStatus.PENDING);

        String prometheusBody = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();

        assertThat(prometheusBody)
                .contains("fintech_transfers_total")
                .contains("fintech_payment_requests_total")
                .contains("fintech_wallet_lock_wait_seconds")
                .contains("fintech_outbox_pending");
    }

    private void seedWalletWithTopup(UUID userId, String displayName, BigDecimal initialBalance) {
        Wallet wallet = walletRepository.save(new Wallet(
                UUID.randomUUID(), userId, initialBalance, BigDecimal.ZERO,
                AccountStatus.ACTIVE, AccountKind.PERSONAL, displayName
        ));
        ledgerEntryRepository.save(new LedgerEntry(
                UUID.randomUUID(), wallet, null, LedgerEntryType.TOPUP,
                initialBalance, initialBalance, BigDecimal.ZERO
        ));
    }
}
