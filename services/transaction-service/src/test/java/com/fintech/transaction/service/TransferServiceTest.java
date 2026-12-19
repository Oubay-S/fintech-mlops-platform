package com.fintech.transaction.service;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.transaction.domain.AccountKind;
import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.domain.Transfer;
import com.fintech.transaction.domain.TransferStatus;
import com.fintech.transaction.domain.TransferType;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.dto.ActivitySummaryResponse;
import com.fintech.transaction.dto.CreateTransferRequest;
import com.fintech.transaction.dto.DecisionResponse;
import com.fintech.transaction.dto.ReviewOutcomeRequest;
import com.fintech.transaction.dto.TransferResponse;
import com.fintech.transaction.repository.LedgerEntryRepository;
import com.fintech.transaction.repository.PaymentRequestRepository;
import com.fintech.transaction.repository.TransferRepository;
import com.fintech.transaction.repository.WalletRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TransferServiceTest {

    @Mock
    private TransferRepository transferRepository;

    @Mock
    private WalletRepository walletRepository;

    @Mock
    private LedgerEntryRepository ledgerEntryRepository;

    @Mock
    private PaymentRequestRepository paymentRequestRepository;

    @Mock
    private WalletService walletService;

    @Mock
    private RiskClient riskClient;

    @Mock
    private OutboxService outboxService;

    private TransferTxService transferTxService;
    private TransferService transferService;

    private UUID senderId;
    private UUID receiverId;
    private Wallet senderWallet;
    private Wallet receiverWallet;

    @BeforeEach
    void setUp() {
        transferTxService = new TransferTxService(
                transferRepository,
                walletRepository,
                ledgerEntryRepository,
                paymentRequestRepository,
                walletService,
                outboxService
        );
        transferService = new TransferService(
                transferRepository,
                walletRepository,
                transferTxService,
                riskClient
        );
        ReflectionTestUtils.setField(transferService, "maxTransferAmount", new BigDecimal("10000000.00"));

        senderId = UUID.randomUUID();
        receiverId = UUID.randomUUID();

        senderWallet = new Wallet(
                UUID.randomUUID(), senderId, new BigDecimal("1000.00"), BigDecimal.ZERO,
                AccountStatus.ACTIVE, AccountKind.PERSONAL, "Sender"
        );
        receiverWallet = new Wallet(
                UUID.randomUUID(), receiverId, new BigDecimal("500.00"), BigDecimal.ZERO,
                AccountStatus.ACTIVE, AccountKind.PERSONAL, "Receiver"
        );
    }

    @Test
    @DisplayName("createTransfer succeeds when funds are available and Risk approves")
    void testCreateTransferApproved() {
        CreateTransferRequest request = new CreateTransferRequest(receiverId, new BigDecimal("200.00"), TransferType.TRANSFER);

        when(walletRepository.findIdByUserId(senderId)).thenReturn(Optional.of(senderWallet.getId()));
        when(walletRepository.findIdByUserId(receiverId)).thenReturn(Optional.of(receiverWallet.getId()));
        when(walletService.lockWalletsInAscendingOrder(senderWallet.getId(), receiverWallet.getId()))
                .thenReturn(new WalletService.LockedWallets(senderWallet, receiverWallet));

        when(transferRepository.save(any(Transfer.class))).thenAnswer(i -> i.getArgument(0));
        when(transferRepository.findByIdForUpdate(any())).thenAnswer(i -> {
            Transfer t = new Transfer(i.getArgument(0), senderId, receiverId, new BigDecimal("200.00"), TransferType.TRANSFER, TransferStatus.PROCESSING);
            return Optional.of(t);
        });

        DecisionResponse decision = new DecisionResponse("APPROVED", null, false, UUID.randomUUID());
        when(riskClient.evaluateTransfer(any())).thenReturn(decision);

        TransferResponse response = transferService.createTransfer(senderId, request);

        assertThat(response.status()).isEqualTo(TransferStatus.COMPLETED);
        assertThat(response.message()).isEqualTo("Transfer completed.");
        verify(outboxService).enqueue(any());
    }

    @Test
    @DisplayName("createTransfer throws RECEIVER_NOT_FOUND on self-transfer attempt")
    void testSelfTransfer() {
        CreateTransferRequest request = new CreateTransferRequest(senderId, new BigDecimal("100.00"), TransferType.TRANSFER);

        assertThatThrownBy(() -> transferService.createTransfer(senderId, request))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.RECEIVER_NOT_FOUND);
    }

    @Test
    @DisplayName("createTransfer throws INSUFFICIENT_FUNDS when available balance is too low")
    void testInsufficientFunds() {
        CreateTransferRequest request = new CreateTransferRequest(receiverId, new BigDecimal("2000.00"), TransferType.TRANSFER);

        when(walletRepository.findIdByUserId(senderId)).thenReturn(Optional.of(senderWallet.getId()));
        when(walletRepository.findIdByUserId(receiverId)).thenReturn(Optional.of(receiverWallet.getId()));
        when(walletService.lockWalletsInAscendingOrder(senderWallet.getId(), receiverWallet.getId()))
                .thenReturn(new WalletService.LockedWallets(senderWallet, receiverWallet));

        assertThatThrownBy(() -> transferService.createTransfer(senderId, request))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.INSUFFICIENT_FUNDS);
    }

    @Test
    @DisplayName("createTransfer throws INVALID_RECEIVER_KIND on CASH_OUT to non-agent")
    void testCashOutToNonAgent() {
        CreateTransferRequest request = new CreateTransferRequest(receiverId, new BigDecimal("100.00"), TransferType.CASH_OUT);

        when(walletRepository.findIdByUserId(senderId)).thenReturn(Optional.of(senderWallet.getId()));
        when(walletRepository.findIdByUserId(receiverId)).thenReturn(Optional.of(receiverWallet.getId()));
        when(walletService.lockWalletsInAscendingOrder(senderWallet.getId(), receiverWallet.getId()))
                .thenReturn(new WalletService.LockedWallets(senderWallet, receiverWallet));

        assertThatThrownBy(() -> transferService.createTransfer(senderId, request))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.INVALID_RECEIVER_KIND);
    }

    @Test
    @DisplayName("createTransfer marks PENDING_REVIEW when Risk returns uncertain/review")
    void testTransferPendingReview() {
        CreateTransferRequest request = new CreateTransferRequest(receiverId, new BigDecimal("100.00"), TransferType.TRANSFER);

        when(walletRepository.findIdByUserId(senderId)).thenReturn(Optional.of(senderWallet.getId()));
        when(walletRepository.findIdByUserId(receiverId)).thenReturn(Optional.of(receiverWallet.getId()));
        when(walletService.lockWalletsInAscendingOrder(senderWallet.getId(), receiverWallet.getId()))
                .thenReturn(new WalletService.LockedWallets(senderWallet, receiverWallet));

        when(transferRepository.save(any(Transfer.class))).thenAnswer(i -> i.getArgument(0));
        when(transferRepository.findByIdForUpdate(any())).thenAnswer(i -> {
            Transfer t = new Transfer(i.getArgument(0), senderId, receiverId, new BigDecimal("100.00"), TransferType.TRANSFER, TransferStatus.PROCESSING);
            return Optional.of(t);
        });

        DecisionResponse decision = new DecisionResponse("PENDING_REVIEW", "MODEL_UNCERTAIN", false, UUID.randomUUID());
        when(riskClient.evaluateTransfer(any())).thenReturn(decision);

        TransferResponse response = transferService.createTransfer(senderId, request);

        assertThat(response.status()).isEqualTo(TransferStatus.PENDING_REVIEW);
        assertThat(response.message()).contains("security review");
        org.mockito.ArgumentCaptor<com.fintech.transaction.dto.DecisionRequest> reqCaptor =
                org.mockito.ArgumentCaptor.forClass(com.fintech.transaction.dto.DecisionRequest.class);
        verify(riskClient).evaluateTransfer(reqCaptor.capture());
        assertThat(reqCaptor.getValue().senderStatus()).isEqualTo("ACTIVE");
        assertThat(reqCaptor.getValue().receiverStatus()).isEqualTo("ACTIVE");
        verify(outboxService).enqueue(any());
    }

    @Test
    @DisplayName("applyReviewOutcome executes approval on pending review transfer")
    void testApplyReviewOutcomeApprove() {
        UUID transferId = UUID.randomUUID();
        Transfer transfer = new Transfer(transferId, senderId, receiverId, new BigDecimal("100.00"), TransferType.TRANSFER, TransferStatus.PENDING_REVIEW);

        when(transferRepository.findByIdForUpdate(transferId)).thenReturn(Optional.of(transfer));
        when(walletRepository.findIdByUserId(senderId)).thenReturn(Optional.of(senderWallet.getId()));
        when(walletRepository.findIdByUserId(receiverId)).thenReturn(Optional.of(receiverWallet.getId()));
        when(walletService.lockWalletsInAscendingOrder(senderWallet.getId(), receiverWallet.getId()))
                .thenReturn(new WalletService.LockedWallets(senderWallet, receiverWallet));

        TransferResponse response = transferService.applyReviewOutcome(transferId, new ReviewOutcomeRequest("APPROVE", UUID.randomUUID()));

        assertThat(response.status()).isEqualTo(TransferStatus.COMPLETED);
    }

    @Test
    @DisplayName("executeTx2 falls back to degraded PENDING_REVIEW on unrecognized Risk decision")
    void testUnrecognizedDecisionFallback() {
        CreateTransferRequest request = new CreateTransferRequest(receiverId, new BigDecimal("100.00"), TransferType.TRANSFER);

        when(walletRepository.findIdByUserId(senderId)).thenReturn(Optional.of(senderWallet.getId()));
        when(walletRepository.findIdByUserId(receiverId)).thenReturn(Optional.of(receiverWallet.getId()));
        when(walletService.lockWalletsInAscendingOrder(senderWallet.getId(), receiverWallet.getId()))
                .thenReturn(new WalletService.LockedWallets(senderWallet, receiverWallet));

        when(transferRepository.save(any(Transfer.class))).thenAnswer(i -> i.getArgument(0));
        when(transferRepository.findByIdForUpdate(any())).thenAnswer(i -> {
            Transfer t = new Transfer(i.getArgument(0), senderId, receiverId, new BigDecimal("100.00"), TransferType.TRANSFER, TransferStatus.PROCESSING);
            return Optional.of(t);
        });

        DecisionResponse decision = new DecisionResponse("UNKNOWN_DECISION", null, false, UUID.randomUUID());
        when(riskClient.evaluateTransfer(any())).thenReturn(decision);

        TransferResponse response = transferService.createTransfer(senderId, request);

        assertThat(response.status()).isEqualTo(TransferStatus.PENDING_REVIEW);
        verify(outboxService).enqueue(any());
    }

    @Test
    @DisplayName("getActivitySummary returns true repository total count instead of capping at 10")
    void testActivitySummaryUsesTrueTotalCount() {
        List<Transfer> recentTen = java.util.Collections.nCopies(
                10,
                new Transfer(UUID.randomUUID(), senderId, receiverId, new BigDecimal("25.00"),
                        TransferType.TRANSFER, TransferStatus.COMPLETED)
        );
        when(walletRepository.findByUserId(senderId)).thenReturn(Optional.of(senderWallet));
        when(transferRepository.countBySenderIdOrReceiverId(senderId, senderId)).thenReturn(25L);
        when(transferRepository.findRecentTransfersByUser(senderId, PageRequest.of(0, 10))).thenReturn(recentTen);

        ActivitySummaryResponse summary = transferService.getActivitySummary(senderId);

        assertThat(summary.totalTransfersCount()).isEqualTo(25L);
        assertThat(summary.recentTransfers()).hasSize(10);
    }

    @Test
    @DisplayName("APPROVED settlement writes RELEASE entry with pre-debit balance_after before DEBIT")
    void testReleaseEntryCarriesPreDebitBalanceAfter() {
        UUID transferId = UUID.randomUUID();
        senderWallet.setBalance(new BigDecimal("1000.00"));
        senderWallet.setHeldAmount(new BigDecimal("150.00"));
        receiverWallet.setBalance(new BigDecimal("500.00"));

        Transfer transfer = new Transfer(
                transferId, senderId, receiverId, new BigDecimal("150.00"),
                TransferType.TRANSFER, TransferStatus.PROCESSING
        );
        when(transferRepository.findByIdForUpdate(transferId)).thenReturn(Optional.of(transfer));
        when(walletRepository.findIdByUserId(senderId)).thenReturn(Optional.of(senderWallet.getId()));
        when(walletRepository.findIdByUserId(receiverId)).thenReturn(Optional.of(receiverWallet.getId()));
        when(walletService.lockWalletsInAscendingOrder(senderWallet.getId(), receiverWallet.getId()))
                .thenReturn(new WalletService.LockedWallets(senderWallet, receiverWallet));

        org.mockito.ArgumentCaptor<com.fintech.transaction.domain.LedgerEntry> captor =
                org.mockito.ArgumentCaptor.forClass(com.fintech.transaction.domain.LedgerEntry.class);

        TransferResponse response = transferTxService.executeTx2(
                transferId, new DecisionResponse("APPROVED", null, false, UUID.randomUUID())
        );

        assertThat(response.status()).isEqualTo(TransferStatus.COMPLETED);
        verify(ledgerEntryRepository, org.mockito.Mockito.times(3)).save(captor.capture());

        List<com.fintech.transaction.domain.LedgerEntry> entries = captor.getAllValues();
        com.fintech.transaction.domain.LedgerEntry releaseEntry = entries.stream()
                .filter(e -> e.getType() == com.fintech.transaction.domain.LedgerEntryType.RELEASE)
                .findFirst().orElseThrow();
        com.fintech.transaction.domain.LedgerEntry debitEntry = entries.stream()
                .filter(e -> e.getType() == com.fintech.transaction.domain.LedgerEntryType.DEBIT)
                .findFirst().orElseThrow();

        assertThat(releaseEntry.getBalanceAfter()).isEqualByComparingTo("1000.00");
        assertThat(releaseEntry.getHeldAfter()).isEqualByComparingTo("0.00");
        assertThat(debitEntry.getBalanceAfter()).isEqualByComparingTo("850.00");
        assertThat(debitEntry.getHeldAfter()).isEqualByComparingTo("0.00");
    }
}
