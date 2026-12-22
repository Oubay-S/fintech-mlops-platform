package com.fintech.audit.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.platform.error.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.stereotype.Component;

import java.time.format.DateTimeParseException;

@Component
@ConditionalOnClass(RabbitListener.class)
public class AuditEventListener {

    private static final Logger log = LoggerFactory.getLogger(AuditEventListener.class);

    private final AuditService auditService;
    private final ObjectMapper objectMapper;

    public AuditEventListener(AuditService auditService, ObjectMapper objectMapper) {
        this.auditService = auditService;
        this.objectMapper = objectMapper;
    }

    @RabbitListener(queues = "${app.messaging.queues.audit-events:audit.events}")
    public void onMessage(String messagePayload) {
        String eventId = "unknown";
        String eventType = "unknown";
        int payloadLength = messagePayload == null ? 0 : messagePayload.length();
        try {
            JsonNode root = objectMapper.readTree(messagePayload);
            if (root.isTextual()) {
                root = objectMapper.readTree(root.asText());
            }
            eventId = root.path("eventId").asText("unknown");
            eventType = root.path("type").asText("unknown");
            auditService.recordEvent(root);
        } catch (BusinessException | JsonProcessingException | IllegalArgumentException | DateTimeParseException e) {
            log.error("Poison audit AMQP event rejected to DLQ [eventId={}, type={}, bytes={}]: {}",
                    eventId, eventType, payloadLength, e.getMessage());
            throw new AmqpRejectAndDontRequeueException("Poison event payload rejected to DLQ", e);
        } catch (Exception e) {
            log.error("Transient failure processing audit AMQP event [eventId={}, type={}, bytes={}]: {}",
                    eventId, eventType, payloadLength, e.getMessage());
            throw new RuntimeException("Error processing audit event message", e);
        }
    }
}
