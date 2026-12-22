package com.fintech.audit.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.audit.domain.AuditChainHead;
import com.fintech.audit.domain.AuditEvent;
import com.fintech.audit.dto.AuditEventResponse;
import com.fintech.audit.dto.ChainVerificationResponse;
import com.fintech.audit.repository.AuditChainHeadRepository;
import com.fintech.audit.repository.AuditEventRepository;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import jakarta.persistence.criteria.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Service
public class AuditService {

    private static final Logger log = LoggerFactory.getLogger(AuditService.class);

    private final AuditEventRepository auditEventRepository;
    private final AuditChainHeadRepository chainHeadRepository;
    private final AuditMetrics metrics;
    private final ObjectMapper objectMapper;

    public AuditService(AuditEventRepository auditEventRepository,
                        AuditChainHeadRepository chainHeadRepository,
                        AuditMetrics metrics,
                        ObjectMapper objectMapper) {
        this.auditEventRepository = auditEventRepository;
        this.chainHeadRepository = chainHeadRepository;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
    }

    /**
     * Appends an EventEnvelope JSON node into the append-only, SHA-256 hash-chained store.
     * Deduplicates idempotently by eventId and serializes chain head updates with PESSIMISTIC_WRITE.
     */
    @Transactional
    public Optional<AuditEventResponse> recordEvent(JsonNode root) {
        if (root == null || root.isMissingNode() || root.isNull()) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Event envelope must not be empty");
        }

        String eventType = textOrNull(root, "type");
        if (eventType == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Event envelope missing required field 'type'");
        }

        String eventIdStr = textOrNull(root, "eventId");
        if (eventIdStr == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Event envelope missing required field 'eventId'");
        }
        UUID eventId = UUID.fromString(eventIdStr);

        if (auditEventRepository.existsByEventId(eventId)) {
            log.debug("Duplicate audit event ignored for eventId={}", eventId);
            return Optional.empty();
        }

        String occurredAtStr = textOrNull(root, "occurredAt");
        Instant occurredAt = (occurredAtStr != null ? Instant.parse(occurredAtStr) : Instant.now())
                .truncatedTo(ChronoUnit.MICROS);

        JsonNode actorNode = root.path("actor");
        String rawActorId = actorNode.isMissingNode() || actorNode.isNull() ? null : textOrNull(actorNode, "id");
        UUID actorId = tryParseUuid(rawActorId);
        String actorLabel = (rawActorId != null && actorId == null) ? truncate(rawActorId, 128) : null;
        String actorRole = actorNode.isMissingNode() || actorNode.isNull() ? null : truncate(textOrNull(actorNode, "role"), 32);

        JsonNode resourceNode = root.path("resource");
        String resourceType = resourceNode.isMissingNode() || resourceNode.isNull() ? null : truncate(textOrNull(resourceNode, "type"), 64);
        String resourceId = resourceNode.isMissingNode() || resourceNode.isNull() ? null : truncate(textOrNull(resourceNode, "id"), 128);

        String correlationId = truncate(textOrNull(root, "correlationId"), 128);
        String action = AuditActionNormalizer.normalize(eventType);

        JsonNode dataNode = root.path("data");
        String detailsJson = serializeDetails(eventType, dataNode);

        // Lock single chain head row so concurrent writers never fork prev_hash
        AuditChainHead head = chainHeadRepository.findByIdForUpdate(AuditChainHead.SINGLETON_ID)
                .orElseGet(() -> chainHeadRepository.saveAndFlush(
                        new AuditChainHead(AuditChainHead.SINGLETON_ID, AuditChainHead.GENESIS_HASH)));

        // Re-check idempotency after acquiring the chain lock
        if (auditEventRepository.existsByEventId(eventId)) {
            log.debug("Duplicate audit event skipped after lock acquisition for eventId={}", eventId);
            return Optional.empty();
        }

        String prevHash = head.getLastHash();
        String hash = AuditHashCalculator.compute(
                prevHash,
                eventId,
                occurredAt,
                actorId,
                actorRole,
                actorLabel,
                action,
                resourceType,
                resourceId,
                correlationId,
                detailsJson
        );

        Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        AuditEvent entity = new AuditEvent(
                UUID.randomUUID(),
                eventId,
                occurredAt,
                actorId,
                actorRole,
                actorLabel,
                action,
                resourceType,
                resourceId,
                correlationId,
                detailsJson,
                prevHash,
                hash,
                now
        );

        try {
            entity = auditEventRepository.saveAndFlush(entity);
        } catch (DataIntegrityViolationException dup) {
            log.debug("Concurrent duplicate audit event skipped for eventId={}", eventId);
            return Optional.empty();
        }

        head.setLastHash(hash);
        head.setUpdatedAt(now);
        chainHeadRepository.saveAndFlush(head);

        metrics.record(action);
        return Optional.of(AuditEventResponse.from(entity));
    }

    @Transactional(readOnly = true)
    public Page<AuditEventResponse> search(UUID actorId,
                                           String action,
                                           String resourceType,
                                           String resourceId,
                                           Instant from,
                                           Instant to,
                                           Pageable pageable) {
        Specification<AuditEvent> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (actorId != null) {
                predicates.add(cb.equal(root.get("actorId"), actorId));
            }
            if (action != null && !action.isBlank()) {
                predicates.add(cb.equal(cb.upper(root.get("action")), action.trim().toUpperCase()));
            }
            if (resourceType != null && !resourceType.isBlank()) {
                predicates.add(cb.equal(cb.lower(root.get("resourceType")), resourceType.trim().toLowerCase()));
            }
            if (resourceId != null && !resourceId.isBlank()) {
                predicates.add(cb.equal(root.get("resourceId"), resourceId.trim()));
            }
            if (from != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("occurredAt"), from));
            }
            if (to != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("occurredAt"), to));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        return auditEventRepository.findAll(spec, pageable).map(AuditEventResponse::from);
    }

    /**
     * Verifies the full SHA-256 hash chain from GENESIS_HASH to the stored chain head.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ChainVerificationResponse verifyChain() {
        List<AuditEvent> events = auditEventRepository.findAllByOrderByCreatedAtAscIdAsc();
        Optional<AuditChainHead> headOpt = chainHeadRepository.findById(AuditChainHead.SINGLETON_ID);
        if (headOpt.isEmpty()) {
            return new ChainVerificationResponse(false, 0, null,
                    "Missing audit_chain_head singleton row");
        }
        if (events.isEmpty()) {
            String headHash = headOpt.get().getLastHash();
            if (!AuditChainHead.GENESIS_HASH.equals(headHash)) {
                return new ChainVerificationResponse(false, 0, null,
                        "Audit event table is empty but chain head does not match genesis hash");
            }
            return new ChainVerificationResponse(true, 0, null, null);
        }

        Map<String, AuditEvent> byPrevHash = new HashMap<>();
        for (AuditEvent event : events) {
            AuditEvent existing = byPrevHash.putIfAbsent(event.getPrevHash(), event);
            if (existing != null) {
                return new ChainVerificationResponse(false, 0, event.getId(),
                        "Hash chain fork detected at prevHash=" + event.getPrevHash());
            }
        }

        String expectedPrev = AuditChainHead.GENESIS_HASH;
        long checked = 0;
        while (checked < events.size()) {
            AuditEvent current = byPrevHash.get(expectedPrev);
            if (current == null) {
                return new ChainVerificationResponse(false, checked, null,
                        "Broken link: no event references prevHash=" + expectedPrev);
            }
            String recomputed = AuditHashCalculator.compute(current);
            if (!recomputed.equals(current.getHash())) {
                return new ChainVerificationResponse(false, checked, current.getId(),
                        "Hash mismatch on audit event " + current.getId());
            }
            expectedPrev = current.getHash();
            checked++;
        }

        if (!headOpt.get().getLastHash().equals(expectedPrev)) {
            return new ChainVerificationResponse(false, checked, null,
                    "Chain head last_hash does not match terminal event hash");
        }
        return new ChainVerificationResponse(true, checked, null, null);
    }

    private String serializeDetails(String eventType, JsonNode dataNode) {
        try {
            Map<String, Object> wrapper = new HashMap<>();
            wrapper.put("eventType", eventType);
            wrapper.put("data", (dataNode == null || dataNode.isMissingNode() || dataNode.isNull())
                    ? objectMapper.createObjectNode()
                    : dataNode);
            return objectMapper.writeValueAsString(wrapper);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (v.isMissingNode() || v.isNull()) {
            return null;
        }
        String text = v.asText();
        return text == null || text.isBlank() ? null : text.trim();
    }

    private static UUID tryParseUuid(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
