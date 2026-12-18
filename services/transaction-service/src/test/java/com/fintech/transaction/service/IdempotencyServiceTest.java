package com.fintech.transaction.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.transaction.domain.IdempotencyKeyId;
import com.fintech.transaction.domain.IdempotencyRecord;
import com.fintech.transaction.repository.IdempotencyRecordRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class IdempotencyServiceTest {

    @Mock
    private IdempotencyRecordRepository idempotencyRecordRepository;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private IdempotencyService idempotencyService;

    private UUID key;
    private UUID userId;
    private String endpoint;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID();
        userId = UUID.randomUUID();
        endpoint = "/transfers";
    }

    @Test
    @DisplayName("startOrReplay records in-progress key when new")
    void testNewKey() {
        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.empty());

        Optional<IdempotencyService.IdempotentReplayResult> result =
                idempotencyService.startOrReplay(key, userId, endpoint, "{\"amount\": 100}");

        assertThat(result).isEmpty();
        verify(idempotencyRecordRepository).saveAndFlush(any(IdempotencyRecord.class));
    }

    @Test
    @DisplayName("startOrReplay throws REQUEST_IN_PROGRESS on concurrent unique constraint race")
    void testConcurrentInsertRace() {
        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.empty());
        when(idempotencyRecordRepository.saveAndFlush(any(IdempotencyRecord.class)))
                .thenThrow(new DataIntegrityViolationException("duplicate key"));

        assertThatThrownBy(() -> idempotencyService.startOrReplay(key, userId, endpoint, "{\"amount\": 100}"))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.REQUEST_IN_PROGRESS);
    }

    @Test
    @DisplayName("startOrReplay replays response when same key and payload completed")
    void testReplay() {
        String payload = "{\"amount\": 100}";
        String hash = idempotencyService.computeHash(payload);

        IdempotencyRecord record = new IdempotencyRecord(key, userId, endpoint, hash);
        record.setResponseStatus(201);
        record.setResponseBody("{\"status\":\"COMPLETED\"}");

        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.of(record));

        Optional<IdempotencyService.IdempotentReplayResult> result =
                idempotencyService.startOrReplay(key, userId, endpoint, payload);

        assertThat(result).isPresent();
        assertThat(result.get().status()).isEqualTo(201);
        assertThat(result.get().bodyJson()).isEqualTo("{\"status\":\"COMPLETED\"}");
    }

    @Test
    @DisplayName("startOrReplay throws IDEMPOTENCY_KEY_REUSED when payload hash differs")
    void testReusedDifferentPayload() {
        IdempotencyRecord record = new IdempotencyRecord(key, userId, endpoint, "different-hash");
        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.of(record));

        assertThatThrownBy(() -> idempotencyService.startOrReplay(key, userId, endpoint, "{\"amount\": 999}"))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.IDEMPOTENCY_KEY_REUSED);
    }

    @Test
    @DisplayName("startOrReplay throws REQUEST_IN_PROGRESS when key is not completed yet")
    void testInProgress() {
        String payload = "{\"amount\": 100}";
        String hash = idempotencyService.computeHash(payload);

        IdempotencyRecord record = new IdempotencyRecord(key, userId, endpoint, hash);
        // responseStatus is null -> in progress
        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.of(record));

        assertThatThrownBy(() -> idempotencyService.startOrReplay(key, userId, endpoint, payload))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.REQUEST_IN_PROGRESS);
    }

    @Test
    @DisplayName("startOrReplay replays finalized transfer when transferId is linked after crash")
    void testCrashRecoveryReplayWhenTransferFinalized() {
        String payload = "{\"amount\": 100}";
        String hash = idempotencyService.computeHash(payload);
        UUID transferId = UUID.randomUUID();

        IdempotencyRecord record = new IdempotencyRecord(key, userId, endpoint, hash);
        record.setTransferId(transferId);
        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.of(record));

        Optional<IdempotencyService.IdempotentReplayResult> result = idempotencyService.startOrReplay(
                key,
                userId,
                endpoint,
                payload,
                201,
                id -> Optional.of(new IdempotencyService.RecoveredTransfer<>(true, java.util.Map.of("id", id.toString(), "status", "COMPLETED")))
        );

        assertThat(result).isPresent();
        assertThat(result.get().status()).isEqualTo(201);
        assertThat(result.get().bodyJson()).contains(transferId.toString()).contains("COMPLETED");
        assertThat(record.isCompleted()).isTrue();
    }

    @Test
    @DisplayName("startOrReplay returns 409 when transferId is linked and transfer is still PROCESSING")
    void testCrashRecoveryStillProcessingReturns409() {
        String payload = "{\"amount\": 100}";
        String hash = idempotencyService.computeHash(payload);
        UUID transferId = UUID.randomUUID();

        IdempotencyRecord record = new IdempotencyRecord(key, userId, endpoint, hash);
        record.setTransferId(transferId);
        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.of(record));

        assertThatThrownBy(() -> idempotencyService.startOrReplay(
                key,
                userId,
                endpoint,
                payload,
                201,
                id -> Optional.of(new IdempotencyService.RecoveredTransfer<>(false, java.util.Map.of("status", "PROCESSING")))
        ))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.REQUEST_IN_PROGRESS);
    }

    @Test
    @DisplayName("startOrReplay reclaims stale uncommitted /transfers key when transferId is null")
    void testStaleUncommittedTransferKeyReclaimed() {
        String payload = "{\"amount\": 100}";
        String hash = idempotencyService.computeHash(payload);

        IdempotencyRecord record = new IdempotencyRecord(key, userId, "/transfers", hash);
        record.setCreatedAt(java.time.Instant.now().minusSeconds(600));
        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.of(record));

        Optional<IdempotencyService.IdempotentReplayResult> result =
                idempotencyService.startOrReplay(key, userId, "/transfers", payload);

        assertThat(result).isEmpty();
        verify(idempotencyRecordRepository).delete(record);
        verify(idempotencyRecordRepository).saveAndFlush(any(IdempotencyRecord.class));
    }

    @Test
    @DisplayName("startOrReplay does NOT reclaim stale incomplete key on non-transfer endpoint")
    void testStaleKeyOnAdminEndpointStays409() {
        String payload = "{\"amount\": 100}";
        String hash = idempotencyService.computeHash(payload);

        IdempotencyRecord record = new IdempotencyRecord(key, userId, "/admin/wallets/1/topup", hash);
        record.setCreatedAt(java.time.Instant.now().minusSeconds(600));
        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.of(record));

        assertThatThrownBy(() -> idempotencyService.startOrReplay(key, userId, "/admin/wallets/1/topup", payload))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.REQUEST_IN_PROGRESS);
    }

    @Test
    @DisplayName("abort preserves incomplete key if transferId is already linked")
    void testAbortPreservesKeyWithTransferId() {
        IdempotencyRecord record = new IdempotencyRecord(key, userId, "/transfers", "hash");
        record.setTransferId(UUID.randomUUID());
        when(idempotencyRecordRepository.findById(any(IdempotencyKeyId.class))).thenReturn(Optional.of(record));

        idempotencyService.abort(key, userId, "/transfers");

        verify(idempotencyRecordRepository, org.mockito.Mockito.never()).delete(record);
    }
}
