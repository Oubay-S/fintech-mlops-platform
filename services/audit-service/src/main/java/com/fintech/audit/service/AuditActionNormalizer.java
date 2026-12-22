package com.fintech.audit.service;

import java.util.Locale;
import java.util.Map;

/**
 * Normalizes platform dot-notation routing keys and legacy PascalCase event types
 * into canonical UPPER_SNAKE audit action names.
 */
public final class AuditActionNormalizer {

    private static final Map<String, String> CANONICAL = Map.ofEntries(
            Map.entry("auth.user.registered", "USER_REGISTERED"),
            Map.entry("userregistered", "USER_REGISTERED"),
            Map.entry("auth.user.created_by_admin", "USER_CREATED_BY_ADMIN"),
            Map.entry("usercreatedbyadmin", "USER_CREATED_BY_ADMIN"),
            Map.entry("auth.login.succeeded", "LOGIN_SUCCESS"),
            Map.entry("auth.login.success", "LOGIN_SUCCESS"),
            Map.entry("loginsucceeded", "LOGIN_SUCCESS"),
            Map.entry("loginsuccess", "LOGIN_SUCCESS"),
            Map.entry("auth.login.failed", "LOGIN_FAILED"),
            Map.entry("loginfailed", "LOGIN_FAILED"),
            Map.entry("customer.profile.updated", "PROFILE_UPDATED"),
            Map.entry("customerprofileupdated", "PROFILE_UPDATED"),
            Map.entry("customer.receiver.lookedup", "RECEIVER_LOOKUP"),
            Map.entry("receiverlookedup", "RECEIVER_LOOKUP"),
            Map.entry("customer.account.status-changed", "ACCOUNT_STATUS_CHANGED"),
            Map.entry("customer.status.changed", "ACCOUNT_STATUS_CHANGED"),
            Map.entry("accountstatuschanged", "ACCOUNT_STATUS_CHANGED"),
            Map.entry("transaction.transfer.created", "TRANSFER_CREATED"),
            Map.entry("transfercreated", "TRANSFER_CREATED"),
            Map.entry("transaction.transfer.completed", "TRANSFER_COMPLETED"),
            Map.entry("transfercompleted", "TRANSFER_COMPLETED"),
            Map.entry("transaction.transfer.rejected", "TRANSFER_REJECTED"),
            Map.entry("transferrejected", "TRANSFER_REJECTED"),
            Map.entry("transaction.transfer.review_queued", "TRANSFER_SENT_TO_REVIEW"),
            Map.entry("transfersenttoreview", "TRANSFER_SENT_TO_REVIEW"),
            Map.entry("transaction.wallet.topped_up", "WALLET_TOPUP"),
            Map.entry("wallettoppedup", "WALLET_TOPUP"),
            Map.entry("transaction.payment_request.created", "PAYMENT_REQUEST_CREATED"),
            Map.entry("paymentrequestcreated", "PAYMENT_REQUEST_CREATED"),
            Map.entry("transaction.payment_request.declined", "PAYMENT_REQUEST_DECLINED"),
            Map.entry("paymentrequestdeclined", "PAYMENT_REQUEST_DECLINED"),
            Map.entry("transaction.payment_request.cancelled", "PAYMENT_REQUEST_CANCELLED"),
            Map.entry("paymentrequestcancelled", "PAYMENT_REQUEST_CANCELLED"),
            Map.entry("transaction.payment_request.expired", "PAYMENT_REQUEST_EXPIRED"),
            Map.entry("paymentrequestexpired", "PAYMENT_REQUEST_EXPIRED"),
            Map.entry("risk.decision.made", "DECISION_MADE"),
            Map.entry("decisionmade", "DECISION_MADE"),
            Map.entry("risk.case.opened", "CASE_OPENED"),
            Map.entry("newcaseopened", "CASE_OPENED"),
            Map.entry("risk.case.viewed", "CASE_VIEWED"),
            Map.entry("caseviewed", "CASE_VIEWED"),
            Map.entry("risk.case.decided", "CASE_DECIDED"),
            Map.entry("reviewdecisionmade", "CASE_DECIDED"),
            Map.entry("risk.case.expired", "CASE_EXPIRED"),
            Map.entry("caseexpired", "CASE_EXPIRED")
    );

    private AuditActionNormalizer() {
    }

    public static String normalize(String eventType) {
        if (eventType == null || eventType.isBlank()) {
            return "UNKNOWN";
        }
        String lower = eventType.trim().toLowerCase(Locale.ROOT);
        String mapped = CANONICAL.get(lower);
        if (mapped != null) {
            return mapped;
        }
        String fallback = lower.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT);
        return fallback.length() > 100 ? fallback.substring(0, 100) : fallback;
    }
}
