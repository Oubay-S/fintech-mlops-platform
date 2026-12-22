package com.fintech.notification.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.notification.domain.NotificationContact;
import com.fintech.notification.repository.NotificationContactRepository;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Maps platform domain event envelopes into user-facing in-app/email notification drafts.
 * Customer-facing drafts deliberately omit internal fraud/risk fields (decisionId, degraded, reasonCode).
 */
@Component
public class NotificationEventMapper {

    public record NotificationDraft(UUID userId, String type, String title, String body, String payloadJson) {
    }

    private final NotificationContactRepository contactRepository;
    private final ObjectMapper objectMapper;

    public NotificationEventMapper(NotificationContactRepository contactRepository, ObjectMapper objectMapper) {
        this.contactRepository = contactRepository;
        this.objectMapper = objectMapper;
    }

    public List<NotificationDraft> map(String eventType, JsonNode data) {
        if (eventType == null || eventType.isBlank() || data == null || data.isMissingNode() || data.isNull()) {
            return List.of();
        }
        String normalized = eventType.toLowerCase();
        List<NotificationDraft> drafts = new ArrayList<>();

        switch (normalized) {
            case "transaction.payment_request.created", "paymentrequestcreated" -> {
                UUID payerId = uuid(data, "payerId");
                UUID requestId = uuid(data, "requestId");
                String amount = text(data, "amount", "0.00");
                if (payerId != null) {
                    drafts.add(new NotificationDraft(
                            payerId,
                            "PAYMENT_REQUEST_CREATED",
                            "New payment request",
                            "You received a payment request of " + amount + ".",
                            toJson(mapOf("requestId", requestId, "amount", amount, "note", text(data, "note", null)))
                    ));
                }
            }
            case "transaction.payment_request.declined", "paymentrequestdeclined" -> {
                UUID requesterId = uuid(data, "requesterId");
                UUID requestId = uuid(data, "requestId");
                if (requesterId != null) {
                    drafts.add(new NotificationDraft(
                            requesterId,
                            "PAYMENT_REQUEST_DECLINED",
                            "Payment request declined",
                            "Your payment request was declined by the payer.",
                            toJson(mapOf("requestId", requestId))
                    ));
                }
            }
            case "transaction.payment_request.cancelled", "paymentrequestcancelled" -> {
                UUID payerId = uuid(data, "payerId");
                UUID requestId = uuid(data, "requestId");
                if (payerId != null) {
                    drafts.add(new NotificationDraft(
                            payerId,
                            "PAYMENT_REQUEST_CANCELLED",
                            "Payment request cancelled",
                            "A pending payment request sent to you was cancelled.",
                            toJson(mapOf("requestId", requestId))
                    ));
                }
            }
            case "transaction.payment_request.expired", "paymentrequestexpired" -> {
                UUID requesterId = uuid(data, "requesterId");
                UUID payerId = uuid(data, "payerId");
                UUID requestId = uuid(data, "requestId");
                String payload = toJson(mapOf("requestId", requestId));
                if (requesterId != null) {
                    drafts.add(new NotificationDraft(
                            requesterId,
                            "PAYMENT_REQUEST_EXPIRED",
                            "Payment request expired",
                            "Your payment request has expired before it was accepted.",
                            payload
                    ));
                }
                if (payerId != null && !payerId.equals(requesterId)) {
                    drafts.add(new NotificationDraft(
                            payerId,
                            "PAYMENT_REQUEST_EXPIRED",
                            "Payment request expired",
                            "A payment request sent to you has expired.",
                            payload
                    ));
                }
            }
            case "transaction.transfer.completed", "transfercompleted" -> {
                UUID senderId = uuid(data, "senderId");
                UUID receiverId = uuid(data, "receiverId");
                UUID transferId = uuid(data, "transferId");
                String amount = text(data, "amount", "0.00");
                String type = text(data, "type", "TRANSFER");
                String payload = toJson(mapOf("transferId", transferId, "amount", amount, "type", type));
                if (senderId != null) {
                    drafts.add(new NotificationDraft(
                            senderId,
                            "TRANSFER_COMPLETED",
                            "Transfer sent",
                            "Your transfer of " + amount + " has completed.",
                            payload
                    ));
                }
                if (receiverId != null && !receiverId.equals(senderId)) {
                    drafts.add(new NotificationDraft(
                            receiverId,
                            "TRANSFER_COMPLETED",
                            "Funds received",
                            "You received a transfer of " + amount + ".",
                            payload
                    ));
                }
            }
            case "transaction.transfer.rejected", "transferrejected" -> {
                UUID senderId = uuid(data, "senderId");
                UUID transferId = uuid(data, "transferId");
                String amount = text(data, "amount", "0.00");
                if (senderId != null) {
                    drafts.add(new NotificationDraft(
                            senderId,
                            "TRANSFER_REJECTED",
                            "Transfer declined",
                            "Your transfer of " + amount + " could not be completed. Any reserved funds have been released.",
                            toJson(mapOf("transferId", transferId, "amount", amount))
                    ));
                }
            }
            case "transaction.transfer.review_queued", "transfersenttoreview" -> {
                UUID senderId = uuid(data, "senderId");
                UUID transferId = uuid(data, "transferId");
                String amount = text(data, "amount", "0.00");
                if (senderId != null) {
                    drafts.add(new NotificationDraft(
                            senderId,
                            "TRANSFER_UNDER_REVIEW",
                            "Transfer under review",
                            "Your transfer of " + amount + " is temporarily under review. We will notify you once it is decided.",
                            toJson(mapOf("transferId", transferId, "amount", amount))
                    ));
                }
            }
            case "transaction.wallet.topped_up", "wallettoppedup" -> {
                UUID userId = uuid(data, "userId");
                if (userId == null) {
                    userId = uuid(data, "ownerId");
                }
                String amount = text(data, "amount", "0.00");
                if (userId != null) {
                    drafts.add(new NotificationDraft(
                            userId,
                            "WALLET_TOPPED_UP",
                            "Wallet topped up",
                            "Your wallet was credited with " + amount + ".",
                            toJson(mapOf("walletId", uuid(data, "walletId"), "amount", amount))
                    ));
                }
            }
            case "customer.account.status-changed", "customer.status.changed", "accountstatuschanged" -> {
                UUID userId = uuid(data, "userId");
                String newStatus = text(data, "newStatus", "UPDATED");
                String reason = text(data, "reason", null);
                if (userId != null) {
                    String body = reason != null && !reason.isBlank()
                            ? "Your account status changed to " + newStatus + ". Reason: " + reason
                            : "Your account status changed to " + newStatus + ".";
                    drafts.add(new NotificationDraft(
                            userId,
                            "ACCOUNT_STATUS_CHANGED",
                            "Account status updated",
                            body,
                            toJson(mapOf("previousStatus", text(data, "previousStatus", null), "newStatus", newStatus))
                    ));
                }
            }
            case "risk.case.opened", "newcaseopened" -> {
                UUID caseId = uuid(data, "caseId");
                UUID transferId = uuid(data, "transferId");
                String amount = text(data, "amount", "0.00");
                int priority = data.path("priority").asInt(0);
                String payload = toJson(mapOf("caseId", caseId, "transferId", transferId, "amount", amount, "priority", priority));
                for (NotificationContact analyst : contactRepository.findByRoleIgnoreCase("ANALYST")) {
                    drafts.add(new NotificationDraft(
                            analyst.getUserId(),
                            "REVIEW_CASE_OPENED",
                            "New review case opened",
                            "A transfer of " + amount + " requires analyst review (priority " + priority + ").",
                            payload
                    ));
                }
            }
            case "risk.case.decided", "reviewdecisionmade" -> {
                UUID senderId = uuid(data, "senderId");
                UUID transferId = uuid(data, "transferId");
                String resolution = text(data, "resolution", "DECIDED");
                boolean approved = "APPROVE".equalsIgnoreCase(resolution);
                if (senderId != null) {
                    drafts.add(new NotificationDraft(
                            senderId,
                            "REVIEW_DECISION_MADE",
                            approved ? "Transfer review approved" : "Transfer review declined",
                            approved
                                    ? "Your reviewed transfer has been approved and processed."
                                    : "Your reviewed transfer was declined. Any reserved funds have been released.",
                            toJson(mapOf("transferId", transferId, "outcome", approved ? "APPROVED" : "REJECTED"))
                    ));
                }
            }
            case "risk.case.expired", "caseexpired" -> {
                UUID senderId = uuid(data, "senderId");
                UUID transferId = uuid(data, "transferId");
                if (senderId != null) {
                    drafts.add(new NotificationDraft(
                            senderId,
                            "REVIEW_CASE_EXPIRED",
                            "Transfer review expired",
                            "Your transfer review expired before a decision was reached. Any reserved funds have been released.",
                            toJson(mapOf("transferId", transferId))
                    ));
                }
            }
            default -> {
                // Unhandled event type ignored intentionally
            }
        }
        return drafts;
    }

    private static UUID uuid(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (v.isMissingNode() || v.isNull() || v.asText().isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(v.asText().trim());
        } catch (IllegalArgumentException e) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                    "Invalid UUID for field '" + field + "'");
        }
    }

    private static String text(JsonNode node, String field, String fallback) {
        JsonNode v = node.path(field);
        if (v.isMissingNode() || v.isNull() || v.asText().isBlank()) {
            return fallback;
        }
        return v.asText();
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] != null) {
                map.put(String.valueOf(kv[i]), kv[i + 1]);
            }
        }
        return map;
    }

    private String toJson(Map<String, Object> map) {
        try {
            return objectMapper.writeValueAsString(map);
        } catch (Exception e) {
            return "{}";
        }
    }
}
