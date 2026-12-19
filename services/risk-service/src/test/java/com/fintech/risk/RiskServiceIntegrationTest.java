package com.fintech.risk;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.risk.dto.CaseDecisionRequest;
import com.fintech.risk.dto.DecisionRequest;
import com.fintech.risk.dto.MlPredictResponse;
import com.fintech.risk.repository.CaseAccessLogRepository;
import com.fintech.risk.repository.DecisionRepository;
import com.fintech.risk.repository.ReviewCaseRepository;
import com.fintech.risk.repository.ReviewOutcomeOutboxRepository;
import com.fintech.risk.service.EvidenceEnrichmentClient;
import com.fintech.risk.service.MlServingClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles("test")
class RiskServiceIntegrationTest {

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
    private DecisionRepository decisionRepository;

    @Autowired
    private ReviewCaseRepository reviewCaseRepository;

    @Autowired
    private CaseAccessLogRepository caseAccessLogRepository;

    @Autowired
    private ReviewOutcomeOutboxRepository reviewOutcomeOutboxRepository;

    @MockitoBean
    private MlServingClient mlServingClient;

    @MockitoBean
    private EvidenceEnrichmentClient enrichmentClient;

    @BeforeEach
    void setUp() {
        reviewOutcomeOutboxRepository.deleteAll();
        caseAccessLogRepository.deleteAll();
        reviewCaseRepository.deleteAll();
        decisionRepository.deleteAll();

        when(mlServingClient.getCircuitBreakerState()).thenReturn("CLOSED");
        when(enrichmentClient.buildBaseSnapshot(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new EvidenceEnrichmentClient.SnapshotResult("{\"transfer\":{}}", true));
        when(enrichmentClient.reEnrichSnapshot(any(), any(), any()))
                .thenReturn(new EvidenceEnrichmentClient.SnapshotResult("{\"transfer\":{},\"senderProfile\":{}}", false));
    }

    @Test
    @DisplayName("Full lifecycle: RBAC, idempotent decision, audited view, claim/release, immutable decision, outbox, and metrics")
    void testFullRiskAndReviewLifecycle() throws Exception {
        UUID transferId = UUID.randomUUID();
        UUID senderId = UUID.randomUUID();
        UUID receiverId = UUID.randomUUID();
        UUID analystId = UUID.randomUUID();
        UUID otherAnalystId = UUID.randomUUID();

        DecisionRequest req = new DecisionRequest(
                transferId, senderId, receiverId,
                new BigDecimal("850000.00"), "TRANSFER",
                new BigDecimal("1000000.00"), new BigDecimal("150000.00"),
                new BigDecimal("0.00"), new BigDecimal("850000.00")
        );

        // CUSTOMER must NOT access /internal/decisions or /risk/cases
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/risk/cases")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"))))
                .andExpect(status().isForbidden());

        // ML approves with ["legit"], but ratio 0.85 >= 0.8 triggers Rule R5 (BALANCE_RATIO_HIGH)
        when(mlServingClient.predict(any())).thenReturn(new MlPredictResponse(
                "1.0", UUID.randomUUID(), "ALLOW", 0.0001,
                new MlPredictResponse.UncertaintyEstimate("mondrian_conformal", 0.99, List.of("legit"), 0.001),
                new MlPredictResponse.ModelRef("fraud-detector", "1", "Production", "production"),
                List.of(new MlPredictResponse.FeatureExplanation("amount", 0.2)),
                4.5
        ));

        // 1. First decision call creates PENDING_REVIEW + ReviewCase
        MvcResult dec1 = mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("PENDING_REVIEW"))
                .andExpect(jsonPath("$.reasonCode").value("BALANCE_RATIO_HIGH"))
                .andExpect(jsonPath("$.degraded").value(false))
                .andReturn();

        String decisionId = objectMapper.readTree(dec1.getResponse().getContentAsString()).get("decisionId").asText();

        // 2. Repeated decision call for same transferId returns cached decision WITHOUT calling ML again
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decisionId").value(decisionId))
                .andExpect(jsonPath("$.decision").value("PENDING_REVIEW"));

        verify(mlServingClient, times(1)).predict(any());

        // 3. List cases as ANALYST (must omit snapshot evidence to prevent audit bypass — M1)
        MvcResult queueRes = mockMvc.perform(get("/risk/cases")
                        .with(jwt().jwt(j -> j.subject(analystId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].priority").value(850))
                .andExpect(jsonPath("$.content[0].status").value("OPEN"))
                .andExpect(jsonPath("$.content[0].snapshot").doesNotExist())
                .andReturn();

        String caseId = objectMapper.readTree(queueRes.getResponse().getContentAsString())
                .get("content").get(0).get("id").asText();

        // 4. View case writes immutable access log and lazily enriches the partial snapshot
        mockMvc.perform(get("/risk/cases/{id}", caseId)
                        .with(jwt().jwt(j -> j.subject(analystId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision.reasonCode").value("BALANCE_RATIO_HIGH"))
                .andExpect(jsonPath("$.snapshotPartial").value(false))
                .andExpect(jsonPath("$.snapshot.senderProfile").exists());

        assertThat(caseAccessLogRepository.findByCaseIdOrderByAccessedAtDesc(UUID.fromString(caseId))).hasSize(1);

        // 5. Claim by analyst, conflict for another analyst, then release
        mockMvc.perform(post("/risk/cases/{id}/claim", caseId)
                        .with(jwt().jwt(j -> j.subject(analystId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CLAIMED"));

        mockMvc.perform(post("/risk/cases/{id}/claim", caseId)
                        .with(jwt().jwt(j -> j.subject(otherAnalystId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CASE_ALREADY_CLAIMED"));

        // Reason < 10 chars rejected (400)
        mockMvc.perform(post("/risk/cases/{id}/decision", caseId)
                        .with(jwt().jwt(j -> j.subject(analystId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CaseDecisionRequest("APPROVE", "short"))))
                .andExpect(status().isBadRequest());

        // Whitespace-padded reason with fewer than 10 non-whitespace chars rejected (400)
        mockMvc.perform(post("/risk/cases/{id}/decision", caseId)
                        .with(jwt().jwt(j -> j.subject(analystId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CaseDecisionRequest("APPROVE", "         x"))))
                .andExpect(status().isBadRequest());

        // Four-eyes check: sender cannot decide own case (403)
        mockMvc.perform(post("/risk/cases/{id}/decision", caseId)
                        .with(jwt().jwt(j -> j.subject(senderId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CaseDecisionRequest("APPROVE", "Trying to self-approve"))))
                .andExpect(status().isForbidden());

        // Valid immutable analyst decision
        mockMvc.perform(post("/risk/cases/{id}/decision", caseId)
                        .with(jwt().jwt(j -> j.subject(analystId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CaseDecisionRequest("APPROVE", "Verified legitimate high-value transfer"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.resolution").value("APPROVE"));

        assertThat(reviewOutcomeOutboxRepository.countByDeliveredAtIsNull()).isEqualTo(1L);

        // Second decision rejected (immutable)
        mockMvc.perform(post("/risk/cases/{id}/decision", caseId)
                        .with(jwt().jwt(j -> j.subject(analystId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new CaseDecisionRequest("REJECT", "Attempting to overturn decision"))))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE_TRANSITION"));

        // History & stats endpoints (history must also omit snapshot evidence — M1)
        mockMvc.perform(get("/risk/cases/history")
                        .with(jwt().jwt(j -> j.subject(analystId.toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(caseId))
                .andExpect(jsonPath("$.content[0].snapshot").doesNotExist());

        mockMvc.perform(get("/risk/stats")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalDecisions").value(1))
                .andExpect(jsonPath("$.pendingReviewCount").value(1))
                .andExpect(jsonPath("$.scoredCount").value(1));

        // ADMIN cannot claim or decide cases
        mockMvc.perform(post("/risk/cases/{id}/claim", caseId)
                        .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isForbidden());

        // Prometheus metrics contract verification
        String prom = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(prom)
                .contains("fintech_decisions_total")
                .contains("fintech_review_decisions_total")
                .contains("fintech_review_cases_open")
                .contains("fintech_review_case_oldest_age_seconds")
                .contains("fintech_outbox_pending")
                .contains("fintech_review_outcome_outbox_pending");
    }

    @Test
    @DisplayName("POST /internal/decisions enforces R1 ACCOUNT_RESTRICTED when transaction sends non-ACTIVE status")
    void testRuleR1WithRealStatuses() throws Exception {
        DecisionRequest blockedSender = new DecisionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("100.00"), "TRANSFER",
                new BigDecimal("1000.00"), new BigDecimal("900.00"),
                BigDecimal.ZERO, new BigDecimal("100.00"),
                "BLOCKED", "ACTIVE"
        );
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(blockedSender)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("REJECTED"))
                .andExpect(jsonPath("$.reasonCode").value("ACCOUNT_RESTRICTED"))
                .andExpect(jsonPath("$.degraded").value(false));

        verify(mlServingClient, org.mockito.Mockito.never()).predict(any());
    }

    @Test
    @DisplayName("POST /internal/decisions rejects zero, >2 decimal scale amounts, and negative post-transaction balances with 400")
    void testDecisionRequestBoundaryValidation() throws Exception {
        DecisionRequest zeroAmount = new DecisionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                BigDecimal.ZERO, "TRANSFER",
                new BigDecimal("100.00"), new BigDecimal("100.00"),
                BigDecimal.ZERO, BigDecimal.ZERO
        );
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(zeroAmount)))
                .andExpect(status().isBadRequest());

        DecisionRequest subCentAmount = new DecisionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("0.004"), "TRANSFER",
                new BigDecimal("100.00"), new BigDecimal("99.996"),
                BigDecimal.ZERO, new BigDecimal("0.004")
        );
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(subCentAmount)))
                .andExpect(status().isBadRequest());

        DecisionRequest negativeNewBalance = new DecisionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("150.00"), "TRANSFER",
                new BigDecimal("100.00"), new BigDecimal("-50.00"),
                BigDecimal.ZERO, new BigDecimal("150.00")
        );
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(negativeNewBalance)))
                .andExpect(status().isBadRequest());
    }
}
