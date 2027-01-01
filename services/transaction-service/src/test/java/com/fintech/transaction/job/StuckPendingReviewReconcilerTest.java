package com.fintech.transaction.job;

import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.domain.TransferStatus;
import com.fintech.transaction.domain.TransferType;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.dto.DecisionRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.repository.WalletRepository;
import com.fintech.transaction.service.RiskClient;
import com.fintech.transaction.service.TransferService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StuckPendingReviewReconcilerTest {

    @Test
    @DisplayName("Reconciles degraded PENDING_REVIEW transfer when Risk returns APPROVED")
    void testReconcilesDegradedPendingReviewOnApproval() {
        StuckTransferClaimService claimService = mock(StuckTransferClaimService.class);
        WalletRepository walletRepository = mock(WalletRepository.class);
        RiskClient riskClient = mock(RiskClient.class);
        TransferService transferService = mock(TransferService.class);

        UUID senderId = UUID.randomUUID();
        UUID receiverId = UUID.randomUUID();
        Transfer stuck = new Transfer(UUID.randomUUID(), senderId, receiverId,
                new BigDecimal("100.00"), TransferType.TRANSFER, TransferStatus.PENDING_REVIEW);
        stuck.setDegraded(true);
        // Persisted pre-hold balances differ from mutated live wallet balances
        stuck.setSenderOldBalance(new BigDecimal("1000.00"));
        stuck.setReceiverOldBalance(new BigDecimal("50.00"));

        Wallet senderWallet = mock(Wallet.class);
        when(senderWallet.getBalance()).thenReturn(new BigDecimal("500.00"));
        when(senderWallet.getOwnerStatus()).thenReturn(AccountStatus.ACTIVE);
        Wallet receiverWallet = mock(Wallet.class);
        when(receiverWallet.getBalance()).thenReturn(new BigDecimal("200.00"));
        when(receiverWallet.getOwnerStatus()).thenReturn(AccountStatus.ACTIVE);

        when(claimService.claimStuckTransfers(any(), anyInt())).thenReturn(List.of());
        when(claimService.claimStuckDegradedPendingReviews(any(), anyInt())).thenReturn(List.of(stuck));
        when(walletRepository.findByUserId(senderId)).thenReturn(Optional.of(senderWallet));
        when(walletRepository.findByUserId(receiverId)).thenReturn(Optional.of(receiverWallet));

        DecisionResponse approved = new DecisionResponse("APPROVED", null, false, UUID.randomUUID());
        when(riskClient.evaluateTransfer(any(DecisionRequest.class))).thenReturn(approved);

        StuckTransferReconciler reconciler = new StuckTransferReconciler(
                claimService, walletRepository, riskClient, transferService);
        ReflectionTestUtils.setField(reconciler, "stuckAfterSeconds", 120L);
        ReflectionTestUtils.setField(reconciler, "pendingReviewRetrySeconds", 120L);

        reconciler.reconcileStuckTransfers();

        ArgumentCaptor<DecisionRequest> captor = ArgumentCaptor.forClass(DecisionRequest.class);
        verify(riskClient).evaluateTransfer(captor.capture());
        assertThat(captor.getValue().senderOldBalance()).isEqualByComparingTo("1000.00");
        assertThat(captor.getValue().senderNewBalance()).isEqualByComparingTo("900.00");
        assertThat(captor.getValue().receiverOldBalance()).isEqualByComparingTo("50.00");
        assertThat(captor.getValue().receiverNewBalance()).isEqualByComparingTo("150.00");
        verify(transferService).executeTx2(eq(stuck.getId()), eq(approved));
    }

    @Test
    @DisplayName("Skips executeTx2 when degraded PENDING_REVIEW transfer still gets degraded PENDING_REVIEW")
    void testSkipsDuplicateReviewEventWhenStillDegraded() {
        StuckTransferClaimService claimService = mock(StuckTransferClaimService.class);
        WalletRepository walletRepository = mock(WalletRepository.class);
        RiskClient riskClient = mock(RiskClient.class);
        TransferService transferService = mock(TransferService.class);

        Transfer stuck = new Transfer(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                new BigDecimal("50.00"), TransferType.TRANSFER, TransferStatus.PENDING_REVIEW);
        stuck.setDegraded(true);

        when(claimService.claimStuckTransfers(any(), anyInt())).thenReturn(List.of());
        when(claimService.claimStuckDegradedPendingReviews(any(), anyInt())).thenReturn(List.of(stuck));
        when(walletRepository.findByUserId(any())).thenReturn(Optional.empty());
        when(riskClient.evaluateTransfer(any(DecisionRequest.class)))
                .thenReturn(new DecisionResponse("PENDING_REVIEW", "SERVICE_DEGRADED", true, UUID.randomUUID()));

        StuckTransferReconciler reconciler = new StuckTransferReconciler(
                claimService, walletRepository, riskClient, transferService);
        ReflectionTestUtils.setField(reconciler, "stuckAfterSeconds", 120L);
        ReflectionTestUtils.setField(reconciler, "pendingReviewRetrySeconds", 120L);

        reconciler.reconcileStuckTransfers();

        verify(transferService, never()).executeTx2(any(), any());
    }
}
