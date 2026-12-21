package com.fintech.notification.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fintech.notification.service.NotificationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/internal/events")
@Tag(name = "Internal Notification Events", description = "HTTP fallback event ingestion endpoint (ROLE_SERVICE only)")
public class InternalNotificationController {

    private final NotificationService notificationService;

    public InternalNotificationController(NotificationService notificationService) {
        this.notificationService = notificationService;
    }

    @PostMapping
    @PreAuthorize("hasRole('SERVICE')")
    @Operation(summary = "Ingest a domain event envelope idempotently (HTTP fallback)")
    public ResponseEntity<Map<String, Object>> ingestEvent(@RequestBody JsonNode eventEnvelope) {
        int created = notificationService.processEvent(eventEnvelope);
        return ResponseEntity.accepted().body(Map.of("accepted", true, "notificationsCreated", created));
    }
}
