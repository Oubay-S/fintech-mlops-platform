package com.fintech.auth.config;

import com.fintech.auth.domain.ServiceClient;
import com.fintech.auth.repository.ServiceClientRepository;
import com.fintech.auth.security.PasswordConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/**
 * Seeds or rotates M2M service clients in {@code auth.service_clients} from environment
 * configuration using the exact SHA-256 scheme verified by {@code AuthService.issueServiceToken}.
 *
 * <p>Skips entries whose secret is blank so local dev without M2M secrets starts cleanly
 * without storing insecure defaults.
 */
@Component
@EnableConfigurationProperties(ServiceClientProperties.class)
public class ServiceClientSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ServiceClientSeeder.class);

    private final ServiceClientProperties properties;
    private final ServiceClientRepository serviceClientRepository;

    public ServiceClientSeeder(ServiceClientProperties properties,
                               ServiceClientRepository serviceClientRepository) {
        this.properties = properties;
        this.serviceClientRepository = serviceClientRepository;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        seedConfiguredClients();
    }

    public int seedConfiguredClients() {
        int seeded = 0;
        for (Map.Entry<String, String> entry : properties.getServiceClients().entrySet()) {
            String clientId = entry.getKey() != null ? entry.getKey().trim() : "";
            String rawSecret = entry.getValue();
            if (clientId.isEmpty() || rawSecret == null || rawSecret.isBlank()) {
                continue;
            }

            String secretHash = PasswordConfig.sha256Hex(rawSecret);
            ServiceClient existing = serviceClientRepository.findById(clientId).orElse(null);
            if (existing == null) {
                serviceClientRepository.save(new ServiceClient(clientId, secretHash, "SERVICE"));
                log.info("Seeded M2M service client '{}' with role SERVICE", clientId);
                seeded++;
            } else if (!secretHash.equals(existing.getSecretHash()) || !"SERVICE".equals(existing.getRole())) {
                existing.setSecretHash(secretHash);
                existing.setRole("SERVICE");
                serviceClientRepository.save(existing);
                log.info("Updated M2M service client '{}' credentials/role", clientId);
                seeded++;
            }
        }
        return seeded;
    }
}
