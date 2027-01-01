package com.fintech.platform.observability;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.correlation.CorrelationIdFilter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class FintechJsonLogFormatterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("Formats single-line JSON with timestamp, level, service, correlationId, hashed userId, and message")
    void testJsonFormatting() throws Exception {
        FintechJsonLogFormatter formatter = new FintechJsonLogFormatter();
        Logger logger = (Logger) LoggerFactory.getLogger("com.fintech.test");
        String rawUserId = "11111111-2222-3333-4444-555555555555";
        String hashedUserId = CorrelationContext.hashUserId(rawUserId);

        LoggingEvent event = new LoggingEvent(
                Logger.class.getName(),
                logger,
                Level.INFO,
                "Transfer \"completed\" successfully",
                null,
                null
        );
        event.setMDCPropertyMap(Map.of(
                "service", "transaction-service",
                CorrelationIdFilter.MDC_KEY, "corr-abc-123",
                CorrelationContext.USER_ID_MDC_KEY, hashedUserId
        ));

        String line = formatter.format(event);
        assertThat(line).endsWith("\n");
        assertThat(line).doesNotContain(rawUserId);

        JsonNode json = objectMapper.readTree(line);
        assertThat(json.path("timestamp").asText()).isNotBlank();
        assertThat(json.path("level").asText()).isEqualTo("INFO");
        assertThat(json.path("service").asText()).isEqualTo("transaction-service");
        assertThat(json.path("correlationId").asText()).isEqualTo("corr-abc-123");
        assertThat(json.path("userId").asText()).isEqualTo(hashedUserId).hasSize(16);
        assertThat(json.path("message").asText()).isEqualTo("Transfer \"completed\" successfully");
        assertThat(hashedUserId).isEqualTo(CorrelationContext.hashUserId(rawUserId));
    }
}
