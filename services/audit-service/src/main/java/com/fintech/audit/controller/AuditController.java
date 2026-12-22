package com.fintech.audit.controller;

import com.fintech.audit.dto.AuditEventResponse;
import com.fintech.audit.dto.ChainVerificationResponse;
import com.fintech.audit.service.AuditService;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

@RestController
@RequestMapping("/audit")
@PreAuthorize("hasRole('ADMIN')")
@Tag(name = "Audit Log", description = "Append-only, hash-chained audit trail (ROLE_ADMIN only)")
public class AuditController {

    private static final int MAX_PAGE_SIZE = 100;
    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "occurredAt", "createdAt", "action", "actorId", "resourceType", "resourceId", "chainSeq"
    );

    private final AuditService auditService;

    public AuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    @GetMapping
    @Operation(summary = "Query immutable audit events with optional filters")
    public Page<AuditEventResponse> search(
            @RequestParam(name = "actorId", required = false) UUID actorId,
            @RequestParam(name = "action", required = false) String action,
            @RequestParam(name = "resourceType", required = false) String resourceType,
            @RequestParam(name = "resourceId", required = false) String resourceId,
            @RequestParam(name = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(name = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @PageableDefault(size = 20, sort = "occurredAt", direction = Sort.Direction.DESC) Pageable pageable) {
        Pageable safePageable = sanitizePageable(pageable);
        return auditService.search(actorId, action, resourceType, resourceId, from, to, safePageable);
    }

    @GetMapping("/verify")
    @Operation(summary = "Verify integrity of the SHA-256 audit hash chain")
    public ChainVerificationResponse verifyChain() {
        return auditService.verifyChain();
    }

    private static Pageable sanitizePageable(Pageable pageable) {
        int size = Math.min(Math.max(pageable.getPageSize(), 1), MAX_PAGE_SIZE);
        for (Sort.Order order : pageable.getSort()) {
            if (!ALLOWED_SORT_FIELDS.contains(order.getProperty())) {
                throw new BusinessException(ErrorCode.VALIDATION_FAILED,
                        "Unsupported sort field: " + order.getProperty());
            }
        }
        return PageRequest.of(pageable.getPageNumber(), size, pageable.getSort());
    }
}
