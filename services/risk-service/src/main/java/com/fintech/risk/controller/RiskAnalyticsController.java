package com.fintech.risk.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fintech.risk.dto.RiskStatsResponse;
import com.fintech.risk.service.MlServingClient;
import com.fintech.risk.service.ReviewCaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/risk")
@PreAuthorize("hasAnyRole('ANALYST', 'ADMIN')")
@Tag(name = "Risk Analytics & ML Proxy", description = "Decision statistics and ML Serving proxy endpoints (staff only)")
public class RiskAnalyticsController {

    private final ReviewCaseService reviewCaseService;
    private final MlServingClient mlServingClient;

    public RiskAnalyticsController(ReviewCaseService reviewCaseService, MlServingClient mlServingClient) {
        this.reviewCaseService = reviewCaseService;
        this.mlServingClient = mlServingClient;
    }

    @GetMapping("/stats")
    @Operation(summary = "Get aggregated risk decision counts, review rate, degraded ratio, and queue health")
    public ResponseEntity<RiskStatsResponse> getStats() {
        return ResponseEntity.ok(reviewCaseService.getStats());
    }

    @GetMapping("/model-info")
    @Operation(summary = "Proxy active ML model metadata and conformal config from ML Serving")
    public ResponseEntity<JsonNode> getModelInfo() {
        return ResponseEntity.ok(mlServingClient.getModelInfo());
    }

    @GetMapping("/viz/{method}")
    @Operation(summary = "Proxy and cache precomputed 2D embedding visualization JSON (pca, tsne, umap)")
    public ResponseEntity<JsonNode> getVisualization(@PathVariable String method) {
        return ResponseEntity.ok(mlServingClient.getVisualization(method));
    }
}
