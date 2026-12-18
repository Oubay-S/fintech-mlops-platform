package com.fintech.transaction;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.transaction.domain.AccountKind;
import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.domain.LedgerEntry;
import com.fintech.transaction.domain.LedgerEntryType;
import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.domain.TransferStatus;
import com.fintech.transaction.domain.TransferType;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.dto.AdminTopUpRequest;
import com.fintech.transaction.dto.CreatePaymentRequest;
import com.fintech.transaction.dto.CreateTransferRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.dto.ReviewOutcomeRequest;
import com.fintech.transaction.repository.IdempotencyRecordRepository;
import com.fintech.transaction.repository.LedgerEntryRepository;
import com.fintech.transaction.repository.PaymentRequestRepository;
import com.fintech.transaction.repository.TransferRepository;
import com.fintech.transaction.repository.WalletRepository;
import com.fintech.transaction.job.PaymentRequestExpiryJob;
import com.fintech.transaction.service.RiskClient;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TransactionIntegrationTest {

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
    private ObjectMapper objectMapper;

    @Autowired
    private WalletRepository walletRepository;

    @Autowired
    private LedgerEntryRepository ledgerEntryRepository;

    @Autowired
    private TransferRepository transferRepository;

    @Autowired
    private PaymentRequestRepository paymentRequestRepository;

    @Autowired
    private IdempotencyRecordRepository idempotencyRecordRepository;

    @Autowired
    private PaymentRequestExpiryJob paymentRequestExpiryJob;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @MockitoBean
    private RiskClient riskClient;

    private UUID userAliceId;
    private UUID userBobId;
    private UUID userCharlieId;
    private UUID agentId;
    private UUID adminId;

    private Wallet aliceWallet;
    private Wallet bobWallet;
    private Wallet agentWallet;

    private static SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor customerJwt(UUID userId) {
        return jwt()
                .jwt(j -> j.subject(userId.toString()).claim("role", "CUSTOMER"))
                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"));
    }

    private static SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor adminJwt(UUID adminId) {
        return jwt()
                .jwt(j -> j.subject(adminId.toString()).claim("role", "ADMIN"))
                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));
    }

    private static SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor serviceJwt(String clientName) {
        return jwt()
                .jwt(j -> j.subject(clientName).claim("role", "SERVICE"))
                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE"));
    }

    @BeforeEach
    void setUp() {
        paymentRequestRepository.deleteAll();
        ledgerEntryRepository.deleteAll();
        transferRepository.deleteAll();
        walletRepository.deleteAll();
        idempotencyRecordRepository.deleteAll();

        userAliceId = UUID.randomUUID();
        userBobId = UUID.randomUUID();
        userCharlieId = UUID.randomUUID();
        agentId = UUID.randomUUID();
        adminId = UUID.randomUUID();

        // Alice: 1,000.00 balance + Topup entry
        aliceWallet = new Wallet(UUID.randomUUID(), userAliceId, new BigDecimal("1000.00"), BigDecimal.ZERO,
                AccountStatus.ACTIVE, AccountKind.PERSONAL, "Alice");
        aliceWallet = walletRepository.save(aliceWallet);
        ledgerEntryRepository.save(new LedgerEntry(UUID.randomUUID(), aliceWallet, null, LedgerEntryType.TOPUP,
                new BigDecimal("1000.00"), new BigDecimal("1000.00"), BigDecimal.ZERO));

        // Bob: 500.00 balance + Topup entry
        bobWallet = new Wallet(UUID.randomUUID(), userBobId, new BigDecimal("500.00"), BigDecimal.ZERO,
                AccountStatus.ACTIVE, AccountKind.PERSONAL, "Bob");
        bobWallet = walletRepository.save(bobWallet);
        ledgerEntryRepository.save(new LedgerEntry(UUID.randomUUID(), bobWallet, null, LedgerEntryType.TOPUP,
                new BigDecimal("500.00"), new BigDecimal("500.00"), BigDecimal.ZERO));

        // Agent: 0.00 balance
        agentWallet = new Wallet(UUID.randomUUID(), agentId, BigDecimal.ZERO, BigDecimal.ZERO,
                AccountStatus.ACTIVE, AccountKind.AGENT, "Cash Agent 1");
        agentWallet = walletRepository.save(agentWallet);

        // Default Risk client mock: returns APPROVED
        when(riskClient.evaluateTransfer(any())).thenReturn(
                new DecisionResponse("APPROVED", null, false, UUID.randomUUID())
        );
    }

    @Test
    @DisplayName("GET /wallet returns authenticated customer's balance")
    void testGetWallet() throws Exception {
        mockMvc.perform(get("/wallet")
                        .with(customerJwt(userAliceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(userAliceId.toString()))
                .andExpect(jsonPath("$.balance").value(1000.00))
                .andExpect(jsonPath("$.availableBalance").value(1000.00))
                .andExpect(jsonPath("$.status").value("ACTIVE"))
                .andExpect(jsonPath("$.kind").value("PERSONAL"));
    }

    @Test
    @DisplayName("GET /wallet/ledger returns customer's append-only ledger entries")
    void testGetLedger() throws Exception {
        mockMvc.perform(get("/wallet/ledger")
                        .with(customerJwt(userAliceId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].type").value("TOPUP"))
                .andExpect(jsonPath("$.content[0].amount").value(1000.00));
    }

    @Test
    @DisplayName("POST /transfers executes transfer and supports Idempotency-Key replay")
    void testTransferAndIdempotencyReplay() throws Exception {
        UUID idemKey = UUID.randomUUID();
        CreateTransferRequest req = new CreateTransferRequest(userBobId, new BigDecimal("250.00"), TransferType.TRANSFER);

        // 1. Initial execution
        mockMvc.perform(post("/transfers")
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", idemKey.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.senderId").value(userAliceId.toString()))
                .andExpect(jsonPath("$.receiverId").value(userBobId.toString()))
                .andExpect(jsonPath("$.amount").value(250.00))
                .andExpect(jsonPath("$.status").value("COMPLETED"))
                .andExpect(jsonPath("$.message").value("Transfer completed."));

        // Verify balances after transfer
        Wallet updatedAlice = walletRepository.findByUserId(userAliceId).orElseThrow();
        Wallet updatedBob = walletRepository.findByUserId(userBobId).orElseThrow();
        assertThat(updatedAlice.getBalance()).isEqualByComparingTo("750.00");
        assertThat(updatedBob.getBalance()).isEqualByComparingTo("750.00");

        // 2. Replay with identical Idempotency-Key
        mockMvc.perform(post("/transfers")
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", idemKey.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replay", "true"))
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        // Balance should NOT have been deducted a second time
        updatedAlice = walletRepository.findByUserId(userAliceId).orElseThrow();
        assertThat(updatedAlice.getBalance()).isEqualByComparingTo("750.00");
    }

    @Test
    @DisplayName("POST /transfers rejects self-transfer with RECEIVER_NOT_FOUND")
    void testTransferSelfTransfer() throws Exception {
        CreateTransferRequest req = new CreateTransferRequest(userAliceId, new BigDecimal("50.00"), TransferType.TRANSFER);

        mockMvc.perform(post("/transfers")
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RECEIVER_NOT_FOUND"));
    }

    @Test
    @DisplayName("POST /transfers rejects insufficient funds with INSUFFICIENT_FUNDS")
    void testTransferInsufficientFunds() throws Exception {
        CreateTransferRequest req = new CreateTransferRequest(userBobId, new BigDecimal("5000.00"), TransferType.TRANSFER);

        mockMvc.perform(post("/transfers")
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));
    }

    @Test
    @DisplayName("POST /transfers CASH_OUT to agent succeeds")
    void testCashOutToAgent() throws Exception {
        CreateTransferRequest req = new CreateTransferRequest(agentId, new BigDecimal("100.00"), TransferType.CASH_OUT);

        mockMvc.perform(post("/transfers")
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.type").value("CASH_OUT"))
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        Wallet updatedAgent = walletRepository.findByUserId(agentId).orElseThrow();
        assertThat(updatedAgent.getBalance()).isEqualByComparingTo("100.00");
    }

    @Test
    @DisplayName("Payment Request Lifecycle: create, poll, and accept")
    void testPaymentRequestLifecycle() throws Exception {
        // 1. Bob creates payment request asking Alice for 75.00
        CreatePaymentRequest createReq = new CreatePaymentRequest(userAliceId, new BigDecimal("75.00"), "Project fee");

        String respStr = mockMvc.perform(post("/payment-requests")
                        .with(customerJwt(userBobId))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createReq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.requesterId").value(userBobId.toString()))
                .andExpect(jsonPath("$.payerId").value(userAliceId.toString()))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.serverTime").exists())
                .andExpect(jsonPath("$.expiresAt").exists())
                .andReturn().getResponse().getContentAsString();

        UUID requestId = UUID.fromString(objectMapper.readTree(respStr).path("id").asText());

        // 2. Alice polls incoming requests
        mockMvc.perform(get("/payment-requests")
                        .with(customerJwt(userAliceId))
                        .param("role", "incoming")
                        .param("status", "PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(requestId.toString()));

        // 3. Alice accepts payment request
        mockMvc.perform(post("/payment-requests/{id}/accept", requestId)
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        PaymentRequest pr = paymentRequestRepository.findById(requestId).orElseThrow();
        assertThat(pr.getStatus().name()).isEqualTo("COMPLETED");

        Wallet updatedAlice = walletRepository.findByUserId(userAliceId).orElseThrow();
        Wallet updatedBob = walletRepository.findByUserId(userBobId).orElseThrow();
        assertThat(updatedAlice.getBalance()).isEqualByComparingTo("925.00");
        assertThat(updatedBob.getBalance()).isEqualByComparingTo("575.00");
    }

    @Test
    @DisplayName("Admin topup and ledger invariant verification (I1, I2, I3)")
    void testAdminTopupAndLedgerVerification() throws Exception {
        AdminTopUpRequest topUpReq = new AdminTopUpRequest(new BigDecimal("500.00"), "Bonus topup");

        mockMvc.perform(post("/admin/wallets/{userId}/topup", userBobId)
                        .with(adminJwt(adminId))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(topUpReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balance").value(1000.00));

        // Ledger verify
        mockMvc.perform(get("/admin/ledger/verify")
                        .with(adminJwt(adminId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("VALID"))
                .andExpect(jsonPath("$.violations").isEmpty());
    }

    @Test
    @DisplayName("POST /internal/events provisions wallet via HTTP fallback")
    void testInternalHttpEventIntake() throws Exception {
        UUID newUserId = UUID.randomUUID();
        String jsonEvent = """
                {
                  "eventId": "%s",
                  "type": "auth.user.registered",
                  "occurredAt": "%s",
                  "correlationId": "%s",
                  "actor": { "id": "%s", "role": "CUSTOMER" },
                  "resource": { "type": "USER", "id": "%s" },
                  "data": {
                    "userId": "%s",
                    "email": "charlie@example.com",
                    "username": "charliec",
                    "phone": "+212611223344",
                    "role": "CUSTOMER",
                    "accountKind": "PERSONAL",
                    "displayName": "Charlie Chaplin",
                    "occurredAt": "%s"
                  }
                }
                """.formatted(UUID.randomUUID(), Instant.now(), UUID.randomUUID(), newUserId, newUserId, newUserId, Instant.now());

        mockMvc.perform(post("/internal/events")
                        .with(serviceJwt("auth-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(jsonEvent))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSED"));

        Wallet charlieWallet = walletRepository.findByUserId(newUserId).orElseThrow();
        assertThat(charlieWallet.getOwnerDisplayName()).isEqualTo("Charlie Chaplin");
        assertThat(charlieWallet.getBalance()).isEqualByComparingTo("1000000.00");
    }

    @Test
    @DisplayName("GET /internal/users/{id}/activity-summary returns user activity for risk snapshot")
    void testInternalActivitySummary() throws Exception {
        mockMvc.perform(get("/internal/users/{id}/activity-summary", userAliceId)
                        .with(serviceJwt("risk-service")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(userAliceId.toString()))
                .andExpect(jsonPath("$.balance").value(1000.00));
    }

    @Test
    @DisplayName("Retrying failed transfer with same Idempotency-Key does not stick in 409 REQUEST_IN_PROGRESS")
    void testIdempotencyReleasedOnFailure() throws Exception {
        UUID idemKey = UUID.randomUUID();
        CreateTransferRequest failReq = new CreateTransferRequest(userBobId, new BigDecimal("5000.00"), TransferType.TRANSFER);

        mockMvc.perform(post("/transfers")
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", idemKey.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(failReq)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));

        // Retrying the exact same failed key must also return 422 INSUFFICIENT_FUNDS, never 409 REQUEST_IN_PROGRESS
        mockMvc.perform(post("/transfers")
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", idemKey.toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(failReq)))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"));
    }

    @Test
    @DisplayName("customer.account.status-changed event updates wallet owner_status and blocks transfers")
    void testAccountStatusChangedEventBlocksWallet() throws Exception {
        String statusEvent = """
                {
                  "eventId": "%s",
                  "type": "customer.account.status-changed",
                  "occurredAt": "%s",
                  "correlationId": "%s",
                  "actor": { "id": "%s", "role": "ADMIN" },
                  "resource": { "type": "CUSTOMER", "id": "%s" },
                  "data": {
                    "userId": "%s",
                    "previousStatus": "ACTIVE",
                    "newStatus": "BLOCKED",
                    "reason": "Fraud investigation",
                    "occurredAt": "%s"
                  }
                }
                """.formatted(UUID.randomUUID(), Instant.now(), UUID.randomUUID(), adminId, userAliceId, userAliceId, Instant.now());

        mockMvc.perform(post("/internal/events")
                        .with(serviceJwt("customer-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(statusEvent))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSED"));

        Wallet updatedAlice = walletRepository.findByUserId(userAliceId).orElseThrow();
        assertThat(updatedAlice.getOwnerStatus()).isEqualTo(AccountStatus.BLOCKED);

        // Attempting transfer from blocked wallet must fail with ACCOUNT_RESTRICTED
        CreateTransferRequest txReq = new CreateTransferRequest(userBobId, new BigDecimal("10.00"), TransferType.TRANSFER);
        mockMvc.perform(post("/transfers")
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(txReq)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_RESTRICTED"));
    }

    @Test
    @DisplayName("PaymentRequest accepted into PENDING_REVIEW syncs to COMPLETED when review-outcome APPROVE arrives")
    void testPaymentRequestSyncsAfterReviewOutcome() throws Exception {
        when(riskClient.evaluateTransfer(any())).thenReturn(
                new DecisionResponse("PENDING_REVIEW", "MODEL_UNCERTAIN", false, UUID.randomUUID())
        );

        CreatePaymentRequest createReq = new CreatePaymentRequest(userAliceId, new BigDecimal("100.00"), "Review test");
        String prJson = mockMvc.perform(post("/payment-requests")
                        .with(customerJwt(userBobId))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(createReq)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        UUID requestId = UUID.fromString(objectMapper.readTree(prJson).path("id").asText());

        String txJson = mockMvc.perform(post("/payment-requests/{id}/accept", requestId)
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING_REVIEW"))
                .andReturn().getResponse().getContentAsString();
        UUID transferId = UUID.fromString(objectMapper.readTree(txJson).path("id").asText());

        PaymentRequest prMid = paymentRequestRepository.findById(requestId).orElseThrow();
        assertThat(prMid.getStatus().name()).isEqualTo("PROCESSING");

        // Analyst approves via Risk Service callback
        mockMvc.perform(post("/internal/transfers/{id}/review-outcome", transferId)
                        .with(serviceJwt("risk-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ReviewOutcomeRequest("APPROVE", UUID.randomUUID()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        PaymentRequest prDone = paymentRequestRepository.findById(requestId).orElseThrow();
        assertThat(prDone.getStatus().name()).isEqualTo("COMPLETED");
    }

    @Test
    @DisplayName("Accepting expired PaymentRequest returns 409 REQUEST_EXPIRED and persists EXPIRED status")
    void testAcceptExpiredPaymentRequestPersistsExpired() throws Exception {
        PaymentRequest expiredPr = new PaymentRequest(
                UUID.randomUUID(), userBobId, userAliceId, new BigDecimal("50.00"), "Old request",
                Instant.now().minus(5, ChronoUnit.MINUTES)
        );
        expiredPr = paymentRequestRepository.save(expiredPr);

        mockMvc.perform(post("/payment-requests/{id}/accept", expiredPr.getId())
                        .with(customerJwt(userAliceId))
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_EXPIRED"));

        PaymentRequest persisted = paymentRequestRepository.findById(expiredPr.getId()).orElseThrow();
        assertThat(persisted.getStatus().name()).isEqualTo("EXPIRED");
    }

    @Test
    @DisplayName("Declining expired PaymentRequest persists EXPIRED without self-deadlock")
    void testDeclineExpiredPaymentRequestPersistsExpired() throws Exception {
        PaymentRequest expiredPr = new PaymentRequest(
                UUID.randomUUID(), userBobId, userAliceId, new BigDecimal("50.00"), "Expired decline",
                Instant.now().minus(5, ChronoUnit.MINUTES)
        );
        expiredPr = paymentRequestRepository.save(expiredPr);

        mockMvc.perform(post("/payment-requests/{id}/decline", expiredPr.getId())
                        .with(customerJwt(userAliceId)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REQUEST_EXPIRED"));

        PaymentRequest persisted = paymentRequestRepository.findById(expiredPr.getId()).orElseThrow();
        assertThat(persisted.getStatus().name()).isEqualTo("EXPIRED");
    }

    @Test
    @DisplayName("POST /internal/transfers/{id}/review-outcome rejects invalid outcome string with 400")
    void testInvalidReviewOutcomeRejected() throws Exception {
        mockMvc.perform(post("/internal/transfers/{id}/review-outcome", UUID.randomUUID())
                        .with(serviceJwt("risk-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ReviewOutcomeRequest("APPROVED", UUID.randomUUID()))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    @DisplayName("POST /internal/events returns 400 VALIDATION_FAILED when known event has missing data")
    void testInternalEventMissingDataRejected() throws Exception {
        String malformedEvent = """
                {
                  "eventId": "%s",
                  "type": "auth.user.registered",
                  "occurredAt": "%s"
                }
                """.formatted(UUID.randomUUID(), Instant.now());

        mockMvc.perform(post("/internal/events")
                        .with(serviceJwt("auth-service"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(malformedEvent))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    @DisplayName("Missing Idempotency-Key header returns 400 on all 4 money-changing POST endpoints")
    void testMissingIdempotencyKeyReturns400() throws Exception {
        CreateTransferRequest txReq = new CreateTransferRequest(userBobId, new BigDecimal("10.00"), TransferType.TRANSFER);
        mockMvc.perform(post("/transfers")
                        .with(customerJwt(userAliceId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(txReq)))
                .andExpect(status().isBadRequest());

        CreatePaymentRequest prReq = new CreatePaymentRequest(userAliceId, new BigDecimal("10.00"), "Test");
        mockMvc.perform(post("/payment-requests")
                        .with(customerJwt(userBobId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(prReq)))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/payment-requests/{id}/accept", UUID.randomUUID())
                        .with(customerJwt(userAliceId)))
                .andExpect(status().isBadRequest());

        AdminTopUpRequest topUpReq = new AdminTopUpRequest(new BigDecimal("50.00"), "Topup");
        mockMvc.perform(post("/admin/wallets/{userId}/topup", userBobId)
                        .with(adminJwt(adminId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(topUpReq)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /internal/users/{id}/activity-summary returns true totalTransfersCount beyond 10")
    void testActivitySummaryTrueTotalCount() throws Exception {
        for (int i = 0; i < 12; i++) {
            Transfer t = new Transfer(UUID.randomUUID(), userAliceId, userBobId, new BigDecimal("1.00"),
                    TransferType.TRANSFER, TransferStatus.COMPLETED);
            transferRepository.save(t);
        }

        mockMvc.perform(get("/internal/users/{id}/activity-summary", userAliceId)
                        .with(serviceJwt("risk-service")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalTransfersCount").value(12))
                .andExpect(jsonPath("$.recentTransfers.length()").value(10));
    }

    @Test
    @DisplayName("PaymentRequestExpiryJob recovers stuck PROCESSING payment request with no transfer")
    void testStuckProcessingPaymentRequestRecovered() {
        PaymentRequest stuckPr = new PaymentRequest(
                UUID.randomUUID(), userBobId, userAliceId, new BigDecimal("45.00"), "Stuck mid-accept",
                Instant.now().minus(5, ChronoUnit.MINUTES)
        );
        stuckPr.setStatus(PaymentRequestStatus.PROCESSING);
        stuckPr = paymentRequestRepository.saveAndFlush(stuckPr);

        // Backdate updated_at past stuck-after threshold (JPA @PrePersist sets updatedAt = now)
        jdbcTemplate.update(
                "UPDATE transaction.payment_requests SET updated_at = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minus(5, ChronoUnit.MINUTES)),
                stuckPr.getId()
        );

        paymentRequestExpiryJob.expirePendingPaymentRequests();

        PaymentRequest recovered = paymentRequestRepository.findById(stuckPr.getId()).orElseThrow();
        assertThat(recovered.getStatus()).isEqualTo(PaymentRequestStatus.EXPIRED);
    }
}
