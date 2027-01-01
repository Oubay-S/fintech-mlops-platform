package com.fintech.risk.controller;

import com.fintech.platform.correlation.CorrelationContext;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.error.ProblemDetail;
import com.fintech.risk.dto.DecisionRequest;
import com.fintech.risk.dto.DecisionResponse;
import com.fintech.risk.service.DecisionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/internal")
@PreAuthorize("hasAuthority('ROLE_SERVICE')")
@Tag(name = "Internal Risk APIs", description = "Machine-to-machine decision endpoint called strictly by transaction-service")
public class InternalDecisionController {

    private static final MediaType PROBLEM_JSON = MediaType.parseMediaType("application/problem+json");

    private final DecisionService decisionService;

    public InternalDecisionController(DecisionService decisionService) {
        this.decisionService = decisionService;
    }

    @PostMapping("/decisions")
    @Operation(summary = "Evaluate a transfer using policy rules R1-R6 and ML Serving (idempotent per transferId)")
    public ResponseEntity<DecisionResponse> evaluateDecision(@Valid @RequestBody DecisionRequest request) {
        return ResponseEntity.ok(decisionService.evaluate(request));
    }

    @ExceptionHandler(DecisionService.ReviewQueueFullException.class)
    public ResponseEntity<ProblemDetail> handleQueueFull(DecisionService.ReviewQueueFullException ex) {
        ErrorCode code = ErrorCode.TEMPORARILY_UNAVAILABLE;
        ProblemDetail detail = new ProblemDetail(
                "https://fintech.local/errors/temporarily-unavailable",
                code.getDefaultTitle(),
                code.getHttpStatus().value(),
                code.name(),
                ex.getMessage(),
                CorrelationContext.getCorrelationId(),
                List.of()
        );
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .contentType(PROBLEM_JSON)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(ex.getRetryAfterSeconds()))
                .body(detail);
    }
}
