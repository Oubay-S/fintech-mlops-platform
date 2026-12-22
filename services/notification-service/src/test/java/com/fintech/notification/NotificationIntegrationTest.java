package com.fintech.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.notification.domain.EmailLog;
import com.fintech.notification.domain.EmailStatus;
import com.fintech.notification.repository.EmailLogRepository;
import com.fintech.notification.repository.NotificationContactRepository;
import com.fintech.notification.repository.NotificationRepository;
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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability
@ActiveProfiles("test")
class NotificationIntegrationTest {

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
    private NotificationRepository notificationRepository;

    @Autowired
    private NotificationContactRepository contactRepository;

    @Autowired
    private EmailLogRepository emailLogRepository;

    @BeforeEach
    void clean() {
        emailLogRepository.deleteAll();
        notificationRepository.deleteAll();
        contactRepository.deleteAll();
    }

    @Test
    @DisplayName("Internal event ingestion is ROLE_SERVICE only, deduplicated, and supports inbox read lifecycle")
    void testFullNotificationLifecycle() throws Exception {
        UUID senderId = UUID.randomUUID();
        UUID receiverId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        // Sync sender contact first
        String registerEnvelope = objectMapper.writeValueAsString(Map.of(
                "eventId", UUID.randomUUID().toString(),
                "type", "auth.user.registered",
                "occurredAt", Instant.now().toString(),
                "data", Map.of(
                        "userId", senderId.toString(),
                        "email", "alice@fintech.test",
                        "displayName", "Alice",
                        "role", "CUSTOMER"
                )
        ));

        // Customer cannot call /internal/events
        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject(senderId.toString()).claim("roles", List.of("CUSTOMER")))
                                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerEnvelope))
                .andExpect(status().isForbidden());

        // Service registers contact
        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject("risk-service").claim("roles", List.of("SERVICE")))
                                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(registerEnvelope))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.notificationsCreated").value(0));

        assertThat(contactRepository.findById(senderId)).isPresent();

        String transferEnvelope = objectMapper.writeValueAsString(Map.of(
                "eventId", eventId.toString(),
                "type", "transaction.transfer.completed",
                "occurredAt", Instant.now().toString(),
                "data", Map.of(
                        "transferId", UUID.randomUUID().toString(),
                        "senderId", senderId.toString(),
                        "receiverId", receiverId.toString(),
                        "amount", "42.00",
                        "type", "TRANSFER"
                )
        ));

        // First delivery creates 2 notifications (sender + receiver)
        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject("transaction-service").claim("roles", List.of("SERVICE")))
                                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(transferEnvelope))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.notificationsCreated").value(2));

        // Duplicate delivery is idempotent (0 created)
        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject("transaction-service").claim("roles", List.of("SERVICE")))
                                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(transferEnvelope))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.notificationsCreated").value(0));

        List<EmailLog> logs = emailLogRepository.findAll();
        assertThat(logs).hasSize(2);
        assertThat(logs).allMatch(l -> l.getStatus() == EmailStatus.SKIPPED); // mail disabled in test profile

        // Sender lists notifications and checks unread count
        mockMvc.perform(get("/notifications/unread-count")
                        .with(jwt().jwt(j -> j.subject(senderId.toString()).claim("roles", List.of("CUSTOMER")))
                                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1));

        UUID senderNotifId = notificationRepository.findByUserIdOrderByCreatedAtDesc(senderId,
                org.springframework.data.domain.PageRequest.of(0, 10)).getContent().get(0).getId();

        // Receiver cannot mark sender's notification as read
        mockMvc.perform(patch("/notifications/" + senderNotifId + "/read")
                        .with(jwt().jwt(j -> j.subject(receiverId.toString()).claim("roles", List.of("CUSTOMER")))
                                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"))))
                .andExpect(status().isNotFound());

        // Sender marks own notification as read
        mockMvc.perform(patch("/notifications/" + senderNotifId + "/read")
                        .with(jwt().jwt(j -> j.subject(senderId.toString()).claim("roles", List.of("CUSTOMER")))
                                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.read").value(true));

        mockMvc.perform(get("/notifications?unread=true")
                        .with(jwt().jwt(j -> j.subject(senderId.toString()).claim("roles", List.of("CUSTOMER")))
                                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content").isEmpty());

        // Receiver marks all read
        mockMvc.perform(post("/notifications/read-all")
                        .with(jwt().jwt(j -> j.subject(receiverId.toString()).claim("roles", List.of("CUSTOMER")))
                                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updated").value(1));

        // Metrics exposed in prometheus endpoint
        String prom = mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(prom).contains("fintech_notifications_sent_total");

        // Malformed UUID on /internal/events returns 400
        String badEnvelope = objectMapper.writeValueAsString(Map.of(
                "eventId", "bad-uuid",
                "type", "transaction.transfer.completed"
        ));
        mockMvc.perform(post("/internal/events")
                        .with(jwt().jwt(j -> j.subject("transaction-service").claim("roles", List.of("SERVICE")))
                                .authorities(new SimpleGrantedAuthority("ROLE_SERVICE")))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(badEnvelope))
                .andExpect(status().isBadRequest());

        // Unsupported sort field on /notifications returns 400
        mockMvc.perform(get("/notifications")
                        .param("sort", "invalidField,asc")
                        .with(jwt().jwt(j -> j.subject(senderId.toString()).claim("roles", List.of("CUSTOMER")))
                                .authorities(new SimpleGrantedAuthority("ROLE_CUSTOMER"))))
                .andExpect(status().isBadRequest());
    }
}
