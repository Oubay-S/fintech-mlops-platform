package com.fintech.transaction.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.transaction.domain.IdempotencyKeyId;
import com.fintech.transaction.domain.IdempotencyRecord;
import com.fintech.transaction.repository.IdempotencyRecordRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    private final IdempotencyRecordRepository idempotencyRecordRepository;
    private final ObjectMapper objectMapper;

    public IdempotencyService(IdempotencyRecordRepository idempotencyRecordRepository, ObjectMapper objectMapper) {
        this.idempotencyRecordRepository = idempotencyRecordRepository;
        this.objectMapper = objectMapper;
    }

    public record IdempotentReplayResult(int status, String bodyJson) {
    }

    /**
     * Executes an action with idempotency protection.
     * Replays stored response if already completed, rejects payload mismatches (422) and concurrent in-flight calls (409),
     * and releases the in-progress lock if the action fails with an exception.
     */
    public <T> ResponseEntity<?> executeIdempotent(
            UUID idempotencyKey,
            UUID userId,
            String endpoint,
            Object requestPayload,
            HttpStatus successStatus,
            Supplier<T> action
    ) {
        if (idempotencyKey == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Idempotency-Key header is required");
        }

        Optional<IdempotentReplayResult> replay = startOrReplay(idempotencyKey, userId, endpoint, requestPayload);
        if (replay.isPresent()) {
            HttpHeaders headers = new HttpHeaders();
            headers.add("Idempotent-Replay", "true");
            headers.setContentType(MediaType.APPLICATION_JSON);
            return new ResponseEntity<>(replay.get().bodyJson(), headers, HttpStatus.valueOf(replay.get().status()));
        }

        try {
            T response = action.get();
            complete(idempotencyKey, userId, endpoint, successStatus.value(), response);
            return ResponseEntity.status(successStatus).body(response);
        } catch (RuntimeException | Error ex) {
            abort(idempotencyKey, userId, endpoint);
            throw ex;
        }
    }

    /**
     * Attempts to acquire an idempotency key.
     * Returns an empty Optional if the key was acquired and processing should continue.
     * Returns an IdempotentReplayResult if a previously completed response should be replayed.
     * Throws BusinessException if the key is already in progress (409) or reused with different payload (422).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<IdempotentReplayResult> startOrReplay(UUID key, UUID userId, String endpoint, Object requestBody) {
        if (key == null || userId == null || endpoint == null) {
            return Optional.empty();
        }

        String requestHash = computeHash(requestBody);
        IdempotencyKeyId keyId = new IdempotencyKeyId(key, userId, endpoint);

        Optional<IdempotencyRecord> existingOpt = idempotencyRecordRepository.findById(keyId);
        if (existingOpt.isPresent()) {
            IdempotencyRecord record = existingOpt.get();

            // Check payload hash
            if (!record.getRequestHash().equals(requestHash)) {
                log.warn("Idempotency key {} reused with different payload by user {}", key, userId);
                throw new BusinessException(
                        ErrorCode.IDEMPOTENCY_KEY_REUSED,
                        "Idempotency key has already been used with different request parameters"
                );
            }

            // Check if still in progress
            if (!record.isCompleted()) {
                log.warn("Idempotency key {} is currently in progress for user {}", key, userId);
                throw new BusinessException(
                        ErrorCode.REQUEST_IN_PROGRESS,
                        "A request with this idempotency key is currently being processed"
                );
            }

            // Return replayed response
            log.info("Replaying cached idempotent response for key {} and user {}", key, userId);
            return Optional.of(new IdempotentReplayResult(record.getResponseStatus(), record.getResponseBody()));
        }

        // Record key as in-progress (catch concurrent insert race cleanly)
        IdempotencyRecord newRecord = new IdempotencyRecord(key, userId, endpoint, requestHash);
        try {
            idempotencyRecordRepository.saveAndFlush(newRecord);
        } catch (DataIntegrityViolationException ex) {
            log.warn("Concurrent request raced on idempotency key {} for user {}", key, userId);
            throw new BusinessException(
                    ErrorCode.REQUEST_IN_PROGRESS,
                    "A request with this idempotency key is currently being processed"
            );
        }
        return Optional.empty();
    }

    /**
     * Stores the completed response for an acquired idempotency key.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void complete(UUID key, UUID userId, String endpoint, int status, Object responseBody) {
        if (key == null || userId == null || endpoint == null) {
            return;
        }

        IdempotencyKeyId keyId = new IdempotencyKeyId(key, userId, endpoint);
        idempotencyRecordRepository.findById(keyId).ifPresent(record -> {
            record.setResponseStatus(status);
            try {
                record.setResponseBody(objectMapper.writeValueAsString(responseBody));
            } catch (JsonProcessingException e) {
                log.error("Failed to serialize response body for idempotency key {}", key, e);
                record.setResponseBody("{}");
            }
            idempotencyRecordRepository.save(record);
        });
    }

    /**
     * Releases an in-progress idempotency key when request processing fails before completion
     * so subsequent retries do not get stuck with 409 REQUEST_IN_PROGRESS.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void abort(UUID key, UUID userId, String endpoint) {
        if (key == null || userId == null || endpoint == null) {
            return;
        }

        IdempotencyKeyId keyId = new IdempotencyKeyId(key, userId, endpoint);
        idempotencyRecordRepository.findById(keyId).ifPresent(record -> {
            if (!record.isCompleted()) {
                idempotencyRecordRepository.delete(record);
                log.debug("Released failed in-progress idempotency key {} for user {}", key, userId);
            }
        });
    }

    public String computeHash(Object payload) {
        if (payload == null) {
            return "";
        }
        try {
            String json = payload instanceof String str ? str : objectMapper.writeValueAsString(payload);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(json.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException | JsonProcessingException e) {
            log.error("Error computing hash for idempotency payload", e);
            return String.valueOf(payload.hashCode());
        }
    }
}
