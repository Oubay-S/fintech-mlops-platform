package com.fintech.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.audit.domain.AuditChainHead;
import com.fintech.audit.repository.AuditChainHeadRepository;
import com.fintech.audit.repository.AuditEventRepository;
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
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles("test")
class AuditIntegrationTest {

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
    private AuditEventRepository auditEventRepository;

    @Autowired
    private AuditChainHeadRepository chainHeadRepository;

    @BeforeEach
    void clean() {
        auditEventRepository.deleteAll();
        chainHeadRepository.deleteAll();
        chainHeadRepository.saveAndFlush(new AuditChainHead(AuditChainHead.SINGLETON_ID, AuditChainHead.GENESIS_HASH));
    }

    @Test
    @DisplayName("GET /audit is ROLE_ADMIN only; POST /internal/events handles UUID and service-name actors idempotently")
    void testAuditRbacFilteringAndHashChain() throws Exception {
        UUID userActor = UUID.randomUUID();
        UUID transferId = UUID.randomUUID();
        UUID event1 = UUID.randomUUID();
        UUID event2 = UUID.randomUUID();

        String envelope1 = objectMapper.writeValueAsString(Map.of(
                "eventId", event1.toString(),
                "type", "transaction.transfer.completed",
                "occurredAt", Instant.now().toString(),
                "correlationId", "corr-1",
                "actor", Map.of("id", userActor.toString(), "role", "CUSTOMER"),
                "resource", Map.of("type", "TRANSFER", "id", transferId.toString()),
                "data", Map.of("amount", "50.00")
        ));

        String envelope2 = objectMapper.writeValueAsString(Map.of(
                "eventId", event2.toString(),
                "type", "risk.decision.made",
                "occurredAt", Instant.now().toString(),
                "correlationId", "corr-1",
                "actor", Map.of("id", "risk-service", "role", "SERVICE"),
                "resource", Map.of("type", "TRANSFER", "id", transferId.toString()),
                "data", Map.of("decision", "APPROVED")
        ));

        // CUSTOMER forbidden on /internal/events and /audit
        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject(userActor.toString()).claim("roles", List.of("CUSTOMER")))
                                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(envelope1))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/audit")
                        .with(jwt().jwt(j -> j.subject(userActor.toString()).claim("roles", List.of("CUSTOMER")))
                                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"))))
                .andExpect(status().isForbidden());

        // ANALYST forbidden on /audit
        mockMvc.perform(get("/audit")
                        .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()).claim("roles", List.of("ANALYST")))
                                .authorities(new SimpleGrantedAuthority("ROLE_ANALYST"))))
                .andExpect(status().isForbidden());

        // SERVICE records both events + duplicate ignored
        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject("transaction-service").claim("roles", List.of("SERVICE")))
                                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(envelope1))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.recorded").value(true));

        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject("transaction-service").claim("roles", List.of("SERVICE")))
                                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(envelope1))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.recorded").value(false));

        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject("risk-service").claim("roles", List.of("SERVICE")))
                                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(envelope2))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.recorded").value(true));

        // ADMIN filters by actorId and action
        mockMvc.perform(get("/audit")
                        .param("actorId", userActor.toString())
                        .param("action", "TRANSFER_COMPLETED")
                        .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()).claim("roles", List.of("ADMIN")))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].action").value("TRANSFER_COMPLETED"));

        // ADMIN verifies non-UUID actorLabel preserved for risk-service
        mockMvc.perform(get("/audit")
                        .param("action", "DECISION_MADE")
                        .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()).claim("roles", List.of("ADMIN")))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.content[0].actorLabel").value("risk-service"));

        // ADMIN verifies unbroken SHA-256 chain
        mockMvc.perform(get("/audit/verify")
                        .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()).claim("roles", List.of("ADMIN")))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(true))
                .andExpect(jsonPath("$.checkedEvents").value(2));

        // Metrics exposed in prometheus endpoint
        String prom = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(prom).contains("fintech_audit_events_total");
    }

    @Test
    @DisplayName("GET /audit/verify fails when audit_chain_head is missing or mismatched on an empty table")
    void testVerifyRejectsMissingOrMismatchedHeadOnEmptyTable() throws Exception {
        // Missing head row
        chainHeadRepository.deleteAll();
        mockMvc.perform(get("/audit/verify")
                        .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()).claim("roles", List.of("ADMIN")))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false));

        // Non-genesis head row on empty table
        chainHeadRepository.saveAndFlush(new AuditChainHead(AuditChainHead.SINGLETON_ID, "a".repeat(64)));
        mockMvc.perform(get("/audit/verify")
                        .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()).claim("roles", List.of("ADMIN")))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.valid").value(false));
    }

    @Test
    @DisplayName("Malformed UUID/timestamp on /internal/events and invalid sort field on /audit return 400")
    void testValidationErrorsReturn400() throws Exception {
        String badUuidEnvelope = objectMapper.writeValueAsString(Map.of(
                "eventId", "not-a-uuid",
                "type", "transaction.transfer.completed"
        ));
        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject("transaction-service").claim("roles", List.of("SERVICE")))
                                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badUuidEnvelope))
                .andExpect(status().isBadRequest());

        String badTimestampEnvelope = objectMapper.writeValueAsString(Map.of(
                "eventId", UUID.randomUUID().toString(),
                "type", "transaction.transfer.completed",
                "occurredAt", "not-a-timestamp"
        ));
        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject("transaction-service").claim("roles", List.of("SERVICE")))
                                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badTimestampEnvelope))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/audit")
                        .param("sort", "nonExistentField,desc")
                        .with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()).claim("roles", List.of("ADMIN")))
                                .authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .andExpect(status().isBadRequest());
    }
}
