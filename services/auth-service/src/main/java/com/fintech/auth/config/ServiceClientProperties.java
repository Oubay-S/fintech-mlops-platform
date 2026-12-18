package com.fintech.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

/**
 * Env-driven machine-to-machine client secrets for seeding {@code auth.service_clients}.
 * Keys are client IDs (e.g. {@code transaction-service}, {@code risk-service}),
 * values are plaintext secrets read from environment variables or Kubernetes Secrets.
 * Never commit literal secrets in YAML or SQL.
 */
@ConfigurationProperties(prefix = "app.security")
public class ServiceClientProperties {

    private Map<String, String> serviceClients = new HashMap<>();

    public Map<String, String> getServiceClients() {
        return serviceClients;
    }

    public void setServiceClients(Map<String, String> serviceClients) {
        this.serviceClients = serviceClients != null ? serviceClients : new HashMap<>();
    }
}
