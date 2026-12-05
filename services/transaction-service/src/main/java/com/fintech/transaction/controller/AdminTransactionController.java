package com.fintech.transaction.controller;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.security.SecurityUtils;
import com.fintech.transaction.dto.AdminTopUpRequest;
import com.fintech.transaction.dto.LedgerVerificationResponse;
import com.fintech.transaction.service.IdempotencyService;
import com.fintech.transaction.service.WalletService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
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
@RequestMapping("/admin")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Admin Operations", description = "Simulated money top-ups and double-entry ledger invariant verification")
public class AdminTransactionController {

    private final WalletService walletService;
    private final IdempotencyService idempotencyService;

    public AdminTransactionController(WalletService walletService, IdempotencyService idempotencyService) {
        this.walletService = walletService;
        this.idempotencyService = idempotencyService;
    }

    @PostMapping("/wallets/{userId}/topup")
    @Operation(summary = "Top up customer or agent wallet with simulated money (Idempotency-Key supported)")
    public ResponseEntity<?> topUpWallet(
            @PathVariable UUID userId,
            @Valid @RequestBody AdminTopUpRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) UUID idempotencyKey
    ) {
        UUID adminId = SecurityUtils.getAuthenticatedUserId();
        if (adminId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "Admin must be authenticated");
        }

        return idempotencyService.executeIdempotent(
                idempotencyKey,
                adminId,
                "/admin/wallets/" + userId + "/topup",
                request,
                HttpStatus.OK,
                () -> walletService.topUpWallet(userId, request.amount(), request.note())
        );
    }

    @GetMapping("/ledger/verify")
    @Operation(summary = "Verify double-entry ledger invariants I1, I2, and I3")
    public ResponseEntity<LedgerVerificationResponse> verifyLedger() {
        return ResponseEntity.ok(walletService.verifyLedger());
    }
}
