package com.fintech.risk;

import com.fasterxml.jackson.databind.ObjectMapper;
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

import java.math.BigDecimal;
import java.util.List;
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

@SpringBootTest(properties = {
        "app.risk.review.max-open=1",
        "app.risk.review.retry-after-seconds=30"
})
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles("test")
class ReviewQueueBackpressureIntegrationTest {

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
    private ReviewCaseRepository reviewCaseRepository;

    @Autowired
    private DecisionRepository decisionRepository;

    @Autowired
    private CaseAccessLogRepository accessLogRepository;

    @Autowired
    private ReviewOutcomeOutboxRepository outboxRepository;

    @MockitoBean
    private MlServingClient mlServingClient;

    @MockitoBean
    private EvidenceEnrichmentClient enrichmentClient;

    @BeforeEach
    void clean() {
        accessLogRepository.deleteAll();
        outboxRepository.deleteAll();
        reviewCaseRepository.deleteAll();
        decisionRepository.deleteAll();
        when(enrichmentClient.buildBaseSnapshot(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new EvidenceEnrichmentClient.SnapshotResult("{\"transfer\":{}}", true));
    }

    @Test
    @DisplayName("max-open=1 returns 503 + Retry-After for new PENDING_REVIEW, allows replays & APPROVED, and omits snapshot in list")
    void testMaxOpenBackpressureAndListOmitsSnapshot() throws Exception {
        MlPredictResponse uncertain = new MlPredictResponse(
                "1.0", UUID.randomUUID(), "HUMAN_REVIEW", 0.45,
                new MlPredictResponse.UncertaintyEstimate("mondrian_conformal", 0.99, List.of("legit", "fraud"), 0.8),
                new MlPredictResponse.ModelRef("fraud-detector", "1", "Production", "production"),
                List.of(), 5.0
        );
        when(mlServingClient.predict(any())).thenReturn(uncertain);

        // 1. First PENDING_REVIEW fills the queue (1/1)
        UUID transfer1 = UUID.randomUUID();
        DecisionRequest req1 = new DecisionRequest(
                transfer1, UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("100.00"), "TRANSFER",
                new BigDecimal("1000.00"), new BigDecimal("900.00"),
                new BigDecimal("50.00"), new BigDecimal("150.00")
        );
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("PENDING_REVIEW"));

        // 2. Second PENDING_REVIEW is refused with 503 + Retry-After: 30 and NOT persisted
        DecisionRequest req2 = new DecisionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("200.00"), "TRANSFER",
                new BigDecimal("1000.00"), new BigDecimal("800.00"),
                new BigDecimal("50.00"), new BigDecimal("250.00")
        );
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req2)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "30"))
                .andExpect(jsonPath("$.code").value("TEMPORARILY_UNAVAILABLE"));

        assertThat(reviewCaseRepository.count()).isEqualTo(1L);
        assertThat(decisionRepository.count()).isEqualTo(1L);

        // 3. Idempotent replay of transfer1 still succeeds
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("PENDING_REVIEW"));

        // 4. APPROVED decision still succeeds even when queue is full
        when(mlServingClient.predict(any())).thenReturn(new MlPredictResponse(
                "1.0", UUID.randomUUID(), "ALLOW", 0.02,
                new MlPredictResponse.UncertaintyEstimate("mondrian_conformal", 0.99, List.of("legit"), 0.05),
                new MlPredictResponse.ModelRef("fraud-detector", "1", "Production", "production"),
                List.of(), 4.0
        ));
        DecisionRequest req3 = new DecisionRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("50.00"), "TRANSFER",
                new BigDecimal("1000.00"), new BigDecimal("950.00"),
                new BigDecimal("50.00"), new BigDecimal("100.00")
        );
        mockMvc.perform(post("/internal/decisions")
                        .with(jwt().authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req3)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.decision").value("APPROVED"));

        // 5. GET /risk/cases omits "snapshot" field (no null leak) and includes decision summary via EntityGraph
        mockMvc.perform(get("/risk/cases")
                        .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()).claim("roles", List.of("ANALYST")))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].snapshot").doesNotExist())
                .andExpect(jsonPath("$.content[0].decision.decision").value("PENDING_REVIEW"));

        // 6. Prometheus exposes backpressure rejection counter
        String prom = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(prom).contains("fintech_review_backpressure_rejections_total");
    }
}
