package com.fintech.transaction.controller;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.security.SecurityUtils;
import com.fintech.transaction.dto.CreatePaymentRequest;
import com.fintech.transaction.dto.PaymentRequestResponse;
import com.fintech.transaction.service.IdempotencyService;
import com.fintech.transaction.service.PaymentRequestService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/payment-requests")
@PreAuthorize("hasRole('CUSTOMER')")
@Tag(name = "Customer Payment Requests", description = "Live payment requests with countdown timer and pop-up polling")
public class PaymentRequestController {

    private final PaymentRequestService paymentRequestService;
    private final IdempotencyService idempotencyService;

    public PaymentRequestController(PaymentRequestService paymentRequestService, IdempotencyService idempotencyService) {
        this.paymentRequestService = paymentRequestService;
        this.idempotencyService = idempotencyService;
    }

    @PostMapping
    @Operation(summary = "Requester creates a live payment request with 2-minute TTL (Idempotency-Key supported)")
    public ResponseEntity<?> createPaymentRequest(
            @Valid @RequestBody CreatePaymentRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) UUID idempotencyKey
    ) {
        UUID requesterId = SecurityUtils.getAuthenticatedUserId();
        if (requesterId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }

        return idempotencyService.executeIdempotent(
                idempotencyKey,
                requesterId,
                "/payment-requests",
                request,
                HttpStatus.CREATED,
                () -> paymentRequestService.createPaymentRequest(requesterId, request)
        );
    }

    @GetMapping
    @Operation(summary = "Get payment requests (incoming for payer pop-up polling, outgoing for requester)")
    public ResponseEntity<Page<PaymentRequestResponse>> getPaymentRequests(
            @RequestParam(required = false, defaultValue = "incoming") String role,
            @RequestParam(required = false) String status,
            @PageableDefault(size = 20) Pageable pageable
    ) {
        UUID userId = SecurityUtils.getAuthenticatedUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }
        return ResponseEntity.ok(paymentRequestService.getPaymentRequests(userId, role, status, pageable));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get payment request details")
    public ResponseEntity<PaymentRequestResponse> getPaymentRequest(@PathVariable UUID id) {
        UUID userId = SecurityUtils.getAuthenticatedUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }
        return ResponseEntity.ok(paymentRequestService.getPaymentRequest(id, userId));
    }

    @PostMapping("/{id}/accept")
    @Operation(summary = "Payer accepts live payment request before TTL expires, triggering transfer creation and risk scoring")
    public ResponseEntity<?> acceptPaymentRequest(
            @PathVariable UUID id,
            @RequestHeader(value = "Idempotency-Key", required = false) UUID idempotencyKey
    ) {
        UUID payerId = SecurityUtils.getAuthenticatedUserId();
        if (payerId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }

        return idempotencyService.executeIdempotent(
                idempotencyKey,
                payerId,
                "/payment-requests/" + id + "/accept",
                id.toString(),
                HttpStatus.OK,
                () -> paymentRequestService.acceptPaymentRequest(id, payerId)
        );
    }

    @PostMapping("/{id}/decline")
    @Operation(summary = "Payer declines incoming payment request")
    public ResponseEntity<PaymentRequestResponse> declinePaymentRequest(@PathVariable UUID id) {
        UUID payerId = SecurityUtils.getAuthenticatedUserId();
        if (payerId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }
        return ResponseEntity.ok(paymentRequestService.declinePaymentRequest(id, payerId));
    }

    @PostMapping("/{id}/cancel")
    @Operation(summary = "Requester cancels outgoing payment request")
    public ResponseEntity<PaymentRequestResponse> cancelPaymentRequest(@PathVariable UUID id) {
        UUID requesterId = SecurityUtils.getAuthenticatedUserId();
        if (requesterId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }
        return ResponseEntity.ok(paymentRequestService.cancelPaymentRequest(id, requesterId));
    }
}
