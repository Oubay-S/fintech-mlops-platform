package com.fintech.audit.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fintech.audit.dto.AuditEventResponse;
import com.fintech.audit.service.AuditService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.Optional;

@RestController
@RequestMapping("/internal/events")
@Tag(name = "Internal Audit Events", description = "HTTP fallback audit event ingestion endpoint (ROLE_SERVICE only)")
public class InternalAuditController {

    private final AuditService auditService;

    public InternalAuditController(AuditService auditService) {
        this.auditService = auditService;
    }

    @PostMapping
    @PreAuthorize("hasRole('SERVICE')")
    @Operation(summary = "Append a domain event envelope idempotently (HTTP fallback)")
    public ResponseEntity<Map<String, Object>> ingestEvent(@RequestBody JsonNode eventEnvelope) {
        Optional<AuditEventResponse> recorded = auditService.recordEvent(eventEnvelope);
        return ResponseEntity.accepted().body(Map.of(
                "accepted", true,
                "recorded", recorded.isPresent()
        ));
    }
}
