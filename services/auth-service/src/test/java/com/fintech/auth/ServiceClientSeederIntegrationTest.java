package com.fintech.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.auth.config.ServiceClientSeeder;
import com.fintech.auth.dto.ServiceTokenRequest;
import com.fintech.auth.repository.ServiceClientRepository;
import com.fintech.auth.security.PasswordConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.security.service-clients.transaction-service=test-only-ephemeral-secret-not-real"
})
class ServiceClientSeederIntegrationTest {

    private static final String TEST_SECRET = "test-only-ephemeral-secret-not-real";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private ServiceClientRepository serviceClientRepository;

    @Autowired
    private ServiceClientSeeder serviceClientSeeder;

    @Test
    @DisplayName("ServiceClientSeeder seeds SHA-256 client secret and issues valid SERVICE JWT")
    void testSeededClientCanObtainServiceToken() throws Exception {
        assertThat(serviceClientRepository.findById("transaction-service"))
                .isPresent()
                .get()
                .satisfies(client -> {
                    assertThat(client.getRole()).isEqualTo("SERVICE");
                    assertThat(client.getSecretHash()).isEqualTo(PasswordConfig.sha256Hex(TEST_SECRET));
                    assertThat(client.getSecretHash()).isNotEqualTo(TEST_SECRET);
                });

        // Re-running seeder is idempotent
        assertThat(serviceClientSeeder.seedConfiguredClients()).isZero();

        // Valid secret returns SERVICE token
        ServiceTokenRequest validReq = new ServiceTokenRequest("transaction-service", TEST_SECRET);
        mockMvc.perform(post("/internal/auth/service-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(validReq)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accessToken").isNotEmpty());

        // Wrong secret is rejected with 401
        ServiceTokenRequest invalidReq = new ServiceTokenRequest("transaction-service", "wrong-secret");
        mockMvc.perform(post("/internal/auth/service-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidReq)))
                .andExpect(status().isUnauthorized());
    }
}
