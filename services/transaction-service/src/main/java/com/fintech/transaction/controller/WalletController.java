package com.fintech.transaction.controller;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.security.SecurityUtils;
import com.fintech.transaction.dto.LedgerEntryResponse;
import com.fintech.transaction.dto.WalletResponse;
import com.fintech.transaction.service.WalletService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/wallet")
@PreAuthorize("hasRole('CUSTOMER')")
@Tag(name = "Customer Wallet", description = "Endpoints for viewing customer wallet balance, held amounts, and ledger history")
public class WalletController {

    private final WalletService walletService;

    public WalletController(WalletService walletService) {
        this.walletService = walletService;
    }

    @GetMapping
    @Operation(summary = "Get authenticated customer's wallet balance")
    public ResponseEntity<WalletResponse> getWallet() {
        UUID userId = SecurityUtils.getAuthenticatedUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }
        return ResponseEntity.ok(walletService.getWalletByUserId(userId));
    }

    @GetMapping("/ledger")
    @Operation(summary = "Get paginated append-only ledger entries for authenticated customer")
    public ResponseEntity<Page<LedgerEntryResponse>> getLedger(
            @PageableDefault(size = 20) Pageable pageable
    ) {
        UUID userId = SecurityUtils.getAuthenticatedUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }
        return ResponseEntity.ok(walletService.getLedgerByUserId(userId, pageable));
    }
}
