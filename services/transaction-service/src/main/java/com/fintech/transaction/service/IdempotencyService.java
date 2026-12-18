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
import org.springframework.beans.factory.annotation.Value;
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
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    private final IdempotencyRecordRepository idempotencyRecordRepository;
    private final ObjectMapper objectMapper;

    @Value("${app.idempotency.stuck-after-seconds:120}")
    private long stuckAfterSeconds = 120;

    public IdempotencyService(IdempotencyRecordRepository idempotencyRecordRepository, ObjectMapper objectMapper) {
        this.idempotencyRecordRepository = idempotencyRecordRepository;
        this.objectMapper = objectMapper;
    }

    public record IdempotentReplayResult(int status, String bodyJson) {
    }

    public record RecoveredTransfer<T>(boolean finalizedForReplay, T payload) {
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
        return executeIdempotentInternal(
                idempotencyKey, userId, endpoint, requestPayload, successStatus,
                ignoredKeyId -> action.get(),
                null
        );
    }

    /**
     * Executes a transfer with safe crash-recovery idempotency:
     * Tx1 links {@code idempotency_keys.transfer_id} inside the same DB transaction as the HOLD.
     * On retry after a crash:
     * <ul>
     *   <li>If {@code transfer_id} is set and the transfer is no longer {@code PROCESSING}, replays it safely.</li>
     *   <li>If {@code transfer_id} is set and the transfer is still {@code PROCESSING}, returns {@code 409 REQUEST_IN_PROGRESS}.</li>
     *   <li>If {@code transfer_id} is {@code null} and older than {@code app.idempotency.stuck-after-seconds},
     *       Tx1 never committed, so it is safe to delete the stale lock and retry.</li>
     * </ul>
     */
    public <T> ResponseEntity<?> executeTransferIdempotent(
            UUID idempotencyKey,
            UUID userId,
            String endpoint,
            Object requestPayload,
            HttpStatus successStatus,
            Function<IdempotencyKeyId, T> action,
            Function<UUID, Optional<RecoveredTransfer<T>>> transferRecoveryLookup
    ) {
        return executeIdempotentInternal(
                idempotencyKey, userId, endpoint, requestPayload, successStatus,
                action, transferRecoveryLookup
        );
    }

    private <T> ResponseEntity<?> executeIdempotentInternal(
            UUID idempotencyKey,
            UUID userId,
            String endpoint,
            Object requestPayload,
            HttpStatus successStatus,
            Function<IdempotencyKeyId, T> action,
            Function<UUID, Optional<RecoveredTransfer<T>>> transferRecoveryLookup
    ) {
        if (idempotencyKey == null) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Idempotency-Key header is required");
        }

        Optional<IdempotentReplayResult> replay = startOrReplay(
                idempotencyKey, userId, endpoint, requestPayload, successStatus.value(), transferRecoveryLookup
        );
        if (replay.isPresent()) {
            HttpHeaders headers = new HttpHeaders();
            headers.add("Idempotent-Replay", "true");
            headers.setContentType(MediaType.APPLICATION_JSON);
            return new ResponseEntity<>(replay.get().bodyJson(), headers, HttpStatus.valueOf(replay.get().status()));
        }

        IdempotencyKeyId keyId = new IdempotencyKeyId(idempotencyKey, userId, endpoint);
        try {
            T response = action.apply(keyId);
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
        return startOrReplay(key, userId, endpoint, requestBody, HttpStatus.CREATED.value(), null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public <T> Optional<IdempotentReplayResult> startOrReplay(
            UUID key,
            UUID userId,
            String endpoint,
            Object requestBody,
            int replayStatusCode,
            Function<UUID, Optional<RecoveredTransfer<T>>> transferRecoveryLookup
    ) {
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
                if (record.getTransferId() != null) {
                    if (transferRecoveryLookup != null) {
                        Optional<RecoveredTransfer<T>> recovered = transferRecoveryLookup.apply(record.getTransferId());
                        if (recovered.isPresent() && recovered.get().finalizedForReplay()) {
                            String bodyJson = serializeResponse(key, recovered.get().payload());
                            record.setResponseStatus(replayStatusCode);
                            record.setResponseBody(bodyJson);
                            idempotencyRecordRepository.save(record);
                            log.info("Recovered and cached idempotent response for key {} from transfer {}", key, record.getTransferId());
                            return Optional.of(new IdempotentReplayResult(replayStatusCode, bodyJson));
                        }
                    }
                    log.warn("Idempotency key {} is linked to in-flight transfer {} for user {}",
                            key, record.getTransferId(), userId);
                    throw new BusinessException(
                            ErrorCode.REQUEST_IN_PROGRESS,
                            "A request with this idempotency key is currently being processed"
                    );
                }

                boolean safeTransferStaleRetry = "/transfers".equals(endpoint)
                        && record.getCreatedAt() != null
                        && record.getCreatedAt().isBefore(Instant.now().minusSeconds(stuckAfterSeconds));
                if (safeTransferStaleRetry) {
                    log.warn("Reclaiming stale uncommitted idempotency key {} (no transfer_id, older than {}s) for user {}",
                            key, stuckAfterSeconds, userId);
                    idempotencyRecordRepository.delete(record);
                    idempotencyRecordRepository.flush();
                } else {
                    log.warn("Idempotency key {} is currently in progress for user {}", key, userId);
                    throw new BusinessException(
                            ErrorCode.REQUEST_IN_PROGRESS,
                            "A request with this idempotency key is currently being processed"
                    );
                }
            } else {
                // Return replayed response
                log.info("Replaying cached idempotent response for key {} and user {}", key, userId);
                return Optional.of(new IdempotentReplayResult(record.getResponseStatus(), record.getResponseBody()));
            }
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
            record.setResponseBody(serializeResponse(key, responseBody));
            idempotencyRecordRepository.save(record);
        });
    }

    /**
     * Releases an in-progress idempotency key ONLY if it has not been linked to a committed transfer,
     * so failed validations can be retried cleanly without risking double-spend after Tx1 commits.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void abort(UUID key, UUID userId, String endpoint) {
        if (key == null || userId == null || endpoint == null) {
            return;
        }

        IdempotencyKeyId keyId = new IdempotencyKeyId(key, userId, endpoint);
        idempotencyRecordRepository.findById(keyId).ifPresent(record -> {
            if (!record.isCompleted() && record.getTransferId() == null) {
                idempotencyRecordRepository.delete(record);
                log.debug("Released failed in-progress idempotency key {} for user {}", key, userId);
            } else if (!record.isCompleted()) {
                log.warn("Preserving in-progress idempotency key {} because transfer {} was already committed",
                        key, record.getTransferId());
            }
        });
    }

    private String serializeResponse(UUID key, Object responseBody) {
        try {
            return objectMapper.writeValueAsString(responseBody);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize response body for idempotency key {}", key, e);
            return "{}";
        }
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
