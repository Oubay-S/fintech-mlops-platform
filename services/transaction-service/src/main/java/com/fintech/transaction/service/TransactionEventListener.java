package com.fintech.transaction.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.dto.AccountStatusChangedEvent;
import com.fintech.transaction.dto.CustomerProfileUpdatedEvent;
import com.fintech.transaction.dto.UserRegisteredEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.UUID;

@Component
@ConditionalOnClass(RabbitListener.class)
public class TransactionEventListener {

    private static final Logger log = LoggerFactory.getLogger(TransactionEventListener.class);

    private final WalletService walletService;
    private final ObjectMapper objectMapper;

    public TransactionEventListener(WalletService walletService, ObjectMapper objectMapper) {
        this.walletService = walletService;
        this.objectMapper = objectMapper;
    }

    @RabbitListener(queues = "${app.messaging.queues.transaction-events:transaction.events}")
    public void onMessage(String messagePayload) {
        try {
            JsonNode root = objectMapper.readTree(messagePayload);
            if (root.isTextual()) {
                root = objectMapper.readTree(root.asText());
            }
            String eventType = root.path("type").asText();
            JsonNode dataNode = root.path("data");

            handleEvent(eventType, dataNode);
        } catch (BusinessException | JsonProcessingException | IllegalArgumentException | DateTimeParseException e) {
            log.error("Poison transaction AMQP event rejected to DLQ: {}", messagePayload, e);
            throw new AmqpRejectAndDontRequeueException("Poison event payload rejected to DLQ", e);
        } catch (Exception e) {
            log.error("Transient failure processing transaction AMQP event payload: {}", messagePayload, e);
            throw new RuntimeException("Error processing event message", e);
        }
    }

    public void handleEvent(String eventType, JsonNode dataNode) {
        if (eventType == null || eventType.isBlank()) {
            return;
        }

        String normalized = eventType.toLowerCase();
        boolean isKnownEvent = switch (normalized) {
            case "auth.user.registered", "userregistered",
                 "customer.profile.updated", "customerprofileupdated",
                 "customer.account.status-changed", "customer.status.changed", "accountstatuschanged" -> true;
            default -> false;
        };

        if (!isKnownEvent) {
            log.debug("TransactionEventListener ignoring unhandled event type: {}", eventType);
            return;
        }

        if (dataNode == null || dataNode.isMissingNode() || dataNode.isNull()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Invalid or missing payload data for " + eventType + " event");
        }

        switch (normalized) {
            case "auth.user.registered", "userregistered" -> {
                UserRegisteredEvent event = parseUserRegisteredEvent(dataNode);
                if (event != null) {
                    walletService.provisionWallet(event);
                }
            }
            case "customer.profile.updated", "customerprofileupdated" -> {
                CustomerProfileUpdatedEvent event = parseCustomerProfileUpdatedEvent(dataNode);
                if (event != null && event.userId() != null) {
                    walletService.updateOwnerDisplayName(event.userId(), event.displayName());
                }
            }
            case "customer.account.status-changed", "customer.status.changed", "accountstatuschanged" -> {
                AccountStatusChangedEvent event = parseAccountStatusChangedEvent(dataNode);
                if (event != null && event.userId() != null && event.newStatus() != null) {
                    try {
                        AccountStatus newStatus = AccountStatus.valueOf(event.newStatus().toUpperCase());
                        walletService.updateOwnerStatus(event.userId(), newStatus);
                    } catch (IllegalArgumentException e) {
                        throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                                "Invalid account status in " + eventType + ": " + event.newStatus());
                    }
                }
            }
        }
    }

    public UserRegisteredEvent parseUserRegisteredEvent(JsonNode node) {
        try {
            return objectMapper.treeToValue(node, UserRegisteredEvent.class);
        } catch (Exception e) {
            UUID userId = UUID.fromString(node.path("userId").asText());
            String email = node.path("email").asText();
            String username = node.path("username").asText();
            String phone = node.path("phone").asText(null);
            String role = node.path("role").asText("CUSTOMER");
            String accountKind = node.path("accountKind").asText("PERSONAL");
            String displayName = node.path("displayName").asText(username);
            Instant occurredAt = node.has("occurredAt")
                    ? Instant.parse(node.path("occurredAt").asText())
                    : Instant.now();
            return new UserRegisteredEvent(userId, email, username, phone, role, accountKind, displayName, occurredAt);
        }
    }

    public CustomerProfileUpdatedEvent parseCustomerProfileUpdatedEvent(JsonNode node) {
        try {
            return objectMapper.treeToValue(node, CustomerProfileUpdatedEvent.class);
        } catch (Exception e) {
            UUID userId = UUID.fromString(node.path("userId").asText());
            String displayName = node.path("displayName").asText();
            Instant occurredAt = node.has("occurredAt")
                    ? Instant.parse(node.path("occurredAt").asText())
                    : Instant.now();
            return new CustomerProfileUpdatedEvent(userId, displayName, occurredAt);
        }
    }

    public AccountStatusChangedEvent parseAccountStatusChangedEvent(JsonNode node) {
        try {
            return objectMapper.treeToValue(node, AccountStatusChangedEvent.class);
        } catch (Exception e) {
            UUID userId = UUID.fromString(node.path("userId").asText());
            String previousStatus = node.path("previousStatus").asText();
            String newStatus = node.path("newStatus").asText();
            String reason = node.path("reason").asText(null);
            UUID adminId = node.has("adminId") && !node.path("adminId").isNull() ? UUID.fromString(node.path("adminId").asText()) : null;
            Instant occurredAt = node.has("occurredAt")
                    ? Instant.parse(node.path("occurredAt").asText())
                    : Instant.now();
            return new AccountStatusChangedEvent(userId, previousStatus, newStatus, reason, adminId, occurredAt);
        }
    }
}
