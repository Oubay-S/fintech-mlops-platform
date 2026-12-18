package com.fintech.transaction.job;

import com.fintech.platform.outbox.OutboxService;
import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.domain.TransferStatus;
import com.fintech.transaction.domain.TransferType;
import com.fintech.transaction.repository.PaymentRequestRepository;
import com.fintech.transaction.repository.TransferRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentRequestExpiryJobTest {

    @Mock
    private PaymentRequestRepository paymentRequestRepository;

    @Mock
    private TransferRepository transferRepository;

    @Mock
    private OutboxService outboxService;

    @InjectMocks
    private PaymentRequestExpiryJob job;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(job, "stuckAfterSeconds", 120L);
    }

    @Test
    @DisplayName("Expires overdue PENDING requests and emits payment_request.expired outbox event")
    void testExpiresPendingRequests() {
        PaymentRequest pr = new PaymentRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("100.00"), "Lunch", Instant.now().minus(1, ChronoUnit.MINUTES)
        );
        when(paymentRequestRepository.findExpiredPendingRequestsForUpdate(any(), eq(PageRequest.of(0, 200))))
                .thenReturn(List.of(pr));
        when(paymentRequestRepository.findStuckProcessingRequestsForUpdate(any(), eq(PageRequest.of(0, 200))))
                .thenReturn(List.of());

        job.expirePendingPaymentRequests();

        assertThat(pr.getStatus()).isEqualTo(PaymentRequestStatus.EXPIRED);
        verify(paymentRequestRepository).save(pr);
        verify(outboxService).enqueue(any());
    }

    @Test
    @DisplayName("Marks stuck PROCESSING request without transfer as EXPIRED when TTL elapsed")
    void testRecoversStuckProcessingPastTtlAsExpired() {
        PaymentRequest stuckPr = new PaymentRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("100.00"), "Stuck", Instant.now().minus(5, ChronoUnit.MINUTES)
        );
        stuckPr.setStatus(PaymentRequestStatus.PROCESSING);

        when(paymentRequestRepository.findExpiredPendingRequestsForUpdate(any(), eq(PageRequest.of(0, 200))))
                .thenReturn(List.of());
        when(paymentRequestRepository.findStuckProcessingRequestsForUpdate(any(), eq(PageRequest.of(0, 200))))
                .thenReturn(List.of(stuckPr));
        when(transferRepository.findFirstByPaymentRequestIdOrderByCreatedAtDesc(stuckPr.getId()))
                .thenReturn(Optional.empty());

        job.expirePendingPaymentRequests();

        assertThat(stuckPr.getStatus()).isEqualTo(PaymentRequestStatus.EXPIRED);
        verify(paymentRequestRepository).save(stuckPr);
        verify(outboxService).enqueue(any());
    }

    @Test
    @DisplayName("Reverts stuck PROCESSING request without transfer back to PENDING if TTL still remains")
    void testRevertsStuckProcessingWithinTtlToPending() {
        PaymentRequest stuckPr = new PaymentRequest(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("100.00"), "Stuck early", Instant.now().plus(5, ChronoUnit.MINUTES)
        );
        stuckPr.setStatus(PaymentRequestStatus.PROCESSING);

        when(paymentRequestRepository.findExpiredPendingRequestsForUpdate(any(), eq(PageRequest.of(0, 200))))
                .thenReturn(List.of());
        when(paymentRequestRepository.findStuckProcessingRequestsForUpdate(any(), eq(PageRequest.of(0, 200))))
                .thenReturn(List.of(stuckPr));
        when(transferRepository.findFirstByPaymentRequestIdOrderByCreatedAtDesc(stuckPr.getId()))
                .thenReturn(Optional.empty());

        job.expirePendingPaymentRequests();

        assertThat(stuckPr.getStatus()).isEqualTo(PaymentRequestStatus.PENDING);
        verify(paymentRequestRepository).save(stuckPr);
        verify(outboxService, never()).enqueue(any());
    }

    @Test
    @DisplayName("Heals stuck PROCESSING request when Tx1 already committed a linked Transfer")
    void testHealsStuckProcessingWhenTransferAlreadyExists() {
        UUID reqId = UUID.randomUUID();
        UUID requesterId = UUID.randomUUID();
        UUID payerId = UUID.randomUUID();
        PaymentRequest stuckPr = new PaymentRequest(
                reqId, requesterId, payerId,
                new BigDecimal("100.00"), "Crash before link", Instant.now().minus(5, ChronoUnit.MINUTES)
        );
        stuckPr.setStatus(PaymentRequestStatus.PROCESSING);

        Transfer existingTransfer = new Transfer(
                UUID.randomUUID(), payerId, requesterId,
                new BigDecimal("100.00"), TransferType.TRANSFER, TransferStatus.COMPLETED
        );
        existingTransfer.setPaymentRequestId(reqId);

        when(paymentRequestRepository.findExpiredPendingRequestsForUpdate(any(), eq(PageRequest.of(0, 200))))
                .thenReturn(List.of());
        when(paymentRequestRepository.findStuckProcessingRequestsForUpdate(any(), eq(PageRequest.of(0, 200))))
                .thenReturn(List.of(stuckPr));
        when(transferRepository.findFirstByPaymentRequestIdOrderByCreatedAtDesc(reqId))
                .thenReturn(Optional.of(existingTransfer));

        job.expirePendingPaymentRequests();

        assertThat(stuckPr.getTransferId()).isEqualTo(existingTransfer.getId());
        assertThat(stuckPr.getStatus()).isEqualTo(PaymentRequestStatus.COMPLETED);
        verify(paymentRequestRepository).save(stuckPr);
        verify(outboxService, never()).enqueue(any());
    }
}
