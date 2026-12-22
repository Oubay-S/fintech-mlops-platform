package com.fintech.notification.service;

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
public class NotificationEventListener {

    private static final Logger log = LoggerFactory.getLogger(NotificationEventListener.class);

    private final NotificationService notificationService;
    private final ObjectMapper objectMapper;

    public NotificationEventListener(NotificationService notificationService, ObjectMapper objectMapper) {
        this.notificationService = notificationService;
        this.objectMapper = objectMapper;
    }

    @RabbitListener(queues = "${app.messaging.queues.notification-events:notification.events}")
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
            notificationService.processEvent(root);
        } catch (BusinessException | JsonProcessingException | IllegalArgumentException | DateTimeParseException e) {
            log.error("Poison notification AMQP event rejected to DLQ [eventId={}, type={}, bytes={}]: {}",
                    eventId, eventType, payloadLength, e.getMessage());
            throw new AmqpRejectAndDontRequeueException("Poison event payload rejected to DLQ", e);
        } catch (Exception e) {
            log.error("Transient failure processing notification AMQP event [eventId={}, type={}, bytes={}]: {}",
                    eventId, eventType, payloadLength, e.getMessage());
            throw new RuntimeException("Error processing notification event message", e);
        }
    }
}
