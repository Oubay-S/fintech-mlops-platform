package com.fintech.risk.controller;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.security.SecurityUtils;
import com.fintech.risk.domain.ReviewCaseStatus;
import com.fintech.risk.dto.CaseDecisionRequest;
import com.fintech.risk.dto.ReviewCaseResponse;
import com.fintech.risk.service.ReviewCaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/risk/cases")
@Tag(name = "Risk Review Cases", description = "Analyst review queue, evidence inspection (audited), soft claims, and immutable decisions")
public class RiskCaseController {

    private final ReviewCaseService reviewCaseService;

    public RiskCaseController(ReviewCaseService reviewCaseService) {
        this.reviewCaseService = reviewCaseService;
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('ANALYST', 'ADMIN')")
    @Operation(summary = "List review queue ordered by priority DESC, deadline ASC")
    public ResponseEntity<Page<ReviewCaseResponse>> listCases(
            @RequestParam(required = false) ReviewCaseStatus status,
            @RequestParam(required = false) Integer minPriority,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant deadlineBefore,
            @RequestParam(required = false) BigDecimal minAmount,
            @RequestParam(required = false) BigDecimal maxAmount,
            @PageableDefault(size = 20) Pageable pageable
    ) {
        return ResponseEntity.ok(reviewCaseService.listCases(
                status, minPriority, deadlineBefore, minAmount, maxAmount, pageable
        ));
    }

    @GetMapping("/history")
    @PreAuthorize("hasRole('ANALYST')")
    @Operation(summary = "Get the authenticated analyst's own decision history")
    public ResponseEntity<Page<ReviewCaseResponse>> getMyHistory(
            @PageableDefault(size = 20) Pageable pageable
    ) {
        UUID analystId = requireAuthenticatedUserId();
        return ResponseEntity.ok(reviewCaseService.getAnalystHistory(analystId, pageable));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAnyRole('ANALYST', 'ADMIN')")
    @Operation(summary = "View full review case evidence snapshot (writes immutable access log and audit event)")
    public ResponseEntity<ReviewCaseResponse> viewCase(@PathVariable UUID id) {
        UUID viewerId = requireAuthenticatedUserId();
        return ResponseEntity.ok(reviewCaseService.viewCase(id, viewerId));
    }

    @PostMapping("/{id}/claim")
    @PreAuthorize("hasRole('ANALYST')")
    @Operation(summary = "Soft-claim a review case")
    public ResponseEntity<ReviewCaseResponse> claimCase(@PathVariable UUID id) {
        UUID analystId = requireAuthenticatedUserId();
        return ResponseEntity.ok(reviewCaseService.claimCase(id, analystId));
    }

    @PostMapping("/{id}/release")
    @PreAuthorize("hasRole('ANALYST')")
    @Operation(summary = "Release a claimed review case back to OPEN")
    public ResponseEntity<ReviewCaseResponse> releaseCase(@PathVariable UUID id) {
        UUID analystId = requireAuthenticatedUserId();
        return ResponseEntity.ok(reviewCaseService.releaseCase(id, analystId));
    }

    @PostMapping("/{id}/decision")
    @PreAuthorize("hasRole('ANALYST')")
    @Operation(summary = "Submit immutable analyst decision (APPROVE or REJECT) with mandatory reason (>= 10 chars)")
    public ResponseEntity<ReviewCaseResponse> submitDecision(
            @PathVariable UUID id,
            @Valid @RequestBody CaseDecisionRequest request
    ) {
        UUID analystId = requireAuthenticatedUserId();
        return ResponseEntity.ok(reviewCaseService.submitDecision(id, analystId, request));
    }

    private UUID requireAuthenticatedUserId() {
        UUID userId = SecurityUtils.getAuthenticatedUserId();
        if (userId == null) {
            throw new BusinessException(ErrorCode.UNAUTHENTICATED, "User must be authenticated");
        }
        return userId;
    }
}
