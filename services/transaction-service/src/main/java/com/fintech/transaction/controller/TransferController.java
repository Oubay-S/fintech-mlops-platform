package com.fintech.transaction.controller;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.security.SecurityUtils;
import com.fintech.transaction.dto.CreateTransferRequest;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.service.IdempotencyService;
import com.fintech.transaction.service.TransferService;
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
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/transfers")
@PreAuthorize("hasRole('CUSTOMER')")
@Tag(name = "Customer Transfers", description = "Initiate and track P2P transfers and cash-out withdrawals")
public class TransferController {

    private final TransferService transferService;
    private final IdempotencyService idempotencyService;

    public TransferController(TransferService transferService, IdempotencyService idempotencyService) {
        this.transferService = transferService;
        this.idempotencyService = idempotencyService;
    }

    @PostMapping
    @Operation(summary = "Create a transfer (TRANSFER or CASH_OUT) with 2-phase execution and risk scoring")
    public ResponseEntity<?> createTransfer(
            @Valid @RequestBody CreateTransferRequest request,
            @RequestHeader("Idempotency-Key") UUID idempotencyKey
    ) {
        UUID senderId = SecurityUtils.getAuthenticatedUserId();
        if (senderId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }

        return idempotencyService.executeTransferIdempotent(
                idempotencyKey,
                senderId,
                "/transfers",
                request,
                HttpStatus.CREATED,
                keyId -> transferService.createTransfer(senderId, request, keyId),
                transferService::lookupTransferForIdempotencyRecovery
        );
    }

    @GetMapping
    @Operation(summary = "Get transfer history for the authenticated user (as sender or receiver)")
    public ResponseEntity<Page<TransferResponse>> getTransfers(@PageableDefault(size = 20) Pageable pageable) {
        UUID userId = SecurityUtils.getAuthenticatedUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }
        return ResponseEntity.ok(transferService.getTransfers(userId, pageable));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get transfer detail (sanitized customer-safe view)")
    public ResponseEntity<TransferResponse> getTransfer(@PathVariable UUID id) {
        UUID userId = SecurityUtils.getAuthenticatedUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }
        return ResponseEntity.ok(transferService.getTransfer(id, userId));
    }
}
