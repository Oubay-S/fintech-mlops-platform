package com.fintech.transaction.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fintech.transaction.dto.ActivitySummaryResponse;
import com.fintech.transaction.dto.ReviewOutcomeRequest;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.service.TransactionEventListener;
import com.fintech.transaction.service.TransferService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/internal")
@PreAuthorize("hasAuthority('ROLE_SERVICE')")
@Tag(name = "Internal M2M APIs", description = "Machine-to-machine service endpoints for Risk decision callbacks and evidence snapshots")
public class InternalTransactionController {

    private static final Logger log = LoggerFactory.getLogger(InternalTransactionController.class);

    private final TransferService transferService;
    private final TransactionEventListener transactionEventListener;

    public InternalTransactionController(TransferService transferService, TransactionEventListener transactionEventListener) {
        this.transferService = transferService;
        this.transactionEventListener = transactionEventListener;
    }

    @PostMapping("/transfers/{id}/review-outcome")
    @Operation(summary = "Process analyst review outcome callback from Risk Service (idempotent)")
    public ResponseEntity<TransferResponse> receiveReviewOutcome(
            @PathVariable UUID id,
            @Valid @RequestBody ReviewOutcomeRequest request
    ) {
        log.info("Received internal review outcome for transfer {}: outcome={}, caseId={}",
                id, request.outcome(), request.caseId());
        return ResponseEntity.ok(transferService.applyReviewOutcome(id, request));
    }

    @GetMapping("/users/{id}/activity-summary")
    @Operation(summary = "Get recent user transaction activity for Risk Service case evidence snapshots")
    public ResponseEntity<ActivitySummaryResponse> getActivitySummary(@PathVariable UUID id) {
        return ResponseEntity.ok(transferService.getActivitySummary(id));
    }

    @PostMapping("/events")
    @Operation(summary = "Option C HTTP fallback event intake")
    public ResponseEntity<Map<String, String>> receiveInternalEvent(@RequestBody JsonNode envelopeNode) {
        String eventType = envelopeNode.path("type").asText();
        log.info("Received internal HTTP event intake of type: {}", eventType);

        JsonNode dataNode = envelopeNode.path("data");
        transactionEventListener.handleEvent(eventType, dataNode);

        return ResponseEntity.ok(Map.of("status", "PROCESSED", "type", eventType));
    }
}
