package com.fintech.transaction.service;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.platform.outbox.OutboxService;
import com.fintech.transaction.domain.AccountKind;
import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.domain.PaymentRequest;
import com.fintech.transaction.domain.PaymentRequestStatus;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.dto.CreatePaymentRequest;
import com.fintech.transaction.dto.PaymentRequestResponse;
import com.fintech.transaction.repository.PaymentRequestRepository;
import com.fintech.transaction.repository.TransferRepository;
import com.fintech.transaction.repository.WalletRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentRequestServiceTest {

    @Mock
    private PaymentRequestRepository paymentRequestRepository;

    @Mock
    private WalletRepository walletRepository;

    @Mock
    private TransferService transferService;

    @Mock
    private TransferRepository transferRepository;

    @Mock
    private OutboxService outboxService;

    private PaymentRequestTxHelper txHelper;
    private PaymentRequestService paymentRequestService;

    private UUID requesterId;
    private UUID payerId;
    private Wallet requesterWallet;
    private Wallet payerWallet;

    @BeforeEach
    void setUp() {
        txHelper = new PaymentRequestTxHelper(paymentRequestRepository, transferRepository, outboxService);
        paymentRequestService = new PaymentRequestService(
                paymentRequestRepository,
                walletRepository,
                transferService,
                txHelper,
                outboxService
        );

        requesterId = UUID.randomUUID();
        payerId = UUID.randomUUID();

        requesterWallet = new Wallet(
                UUID.randomUUID(), requesterId, new BigDecimal("500.00"), BigDecimal.ZERO,
                AccountStatus.ACTIVE, AccountKind.PERSONAL, "Requester"
        );
        payerWallet = new Wallet(
                UUID.randomUUID(), payerId, new BigDecimal("1000.00"), BigDecimal.ZERO,
                AccountStatus.ACTIVE, AccountKind.PERSONAL, "Payer"
        );

        ReflectionTestUtils.setField(paymentRequestService, "requestTtlSeconds", 120L);
        ReflectionTestUtils.setField(paymentRequestService, "maxRequestsPerMinute", 5L);
        ReflectionTestUtils.setField(paymentRequestService, "maxTransferAmount", new BigDecimal("10000000.00"));
    }

    @Test
    @DisplayName("createPaymentRequest creates pending request with TTL and emits outbox event")
    void testCreateSuccess() {
        CreatePaymentRequest request = new CreatePaymentRequest(payerId, new BigDecimal("150.00"), "Lunch");

        when(walletRepository.findByUserIdForUpdate(requesterId)).thenReturn(Optional.of(requesterWallet));
        when(walletRepository.findByUserId(payerId)).thenReturn(Optional.of(payerWallet));
        when(paymentRequestRepository.countByRequesterIdAndCreatedAtAfter(any(), any())).thenReturn(0L);
        when(paymentRequestRepository.findByRequesterIdAndPayerIdAndStatus(requesterId, payerId, PaymentRequestStatus.PENDING))
                .thenReturn(Optional.empty());
        when(paymentRequestRepository.existsByRequesterIdAndPayerIdAndStatus(requesterId, payerId, PaymentRequestStatus.PENDING))
                .thenReturn(false);
        when(paymentRequestRepository.saveAndFlush(any(PaymentRequest.class))).thenAnswer(i -> i.getArgument(0));

        PaymentRequestResponse response = paymentRequestService.createPaymentRequest(requesterId, request);

        assertThat(response.requesterId()).isEqualTo(requesterId);
        assertThat(response.payerId()).isEqualTo(payerId);
        assertThat(response.amount()).isEqualByComparingTo("150.00");
        assertThat(response.status()).isEqualTo(PaymentRequestStatus.PENDING);
        verify(outboxService).enqueue(any());
    }

    @Test
    @DisplayName("createPaymentRequest throws RATE_LIMITED when more than 5 requests created in 1 minute")
    void testRateLimit() {
        CreatePaymentRequest request = new CreatePaymentRequest(payerId, new BigDecimal("50.00"), "Rate limit test");

        when(walletRepository.findByUserIdForUpdate(requesterId)).thenReturn(Optional.of(requesterWallet));
        when(walletRepository.findByUserId(payerId)).thenReturn(Optional.of(payerWallet));
        when(paymentRequestRepository.countByRequesterIdAndCreatedAtAfter(any(), any())).thenReturn(5L);

        assertThatThrownBy(() -> paymentRequestService.createPaymentRequest(requesterId, request))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.RATE_LIMITED);
    }

    @Test
    @DisplayName("acceptPaymentRequest throws REQUEST_EXPIRED and persists EXPIRED when TTL has elapsed")
    void testAcceptExpired() {
        UUID reqId = UUID.randomUUID();
        PaymentRequest pr = new PaymentRequest(reqId, requesterId, payerId, new BigDecimal("100.00"), "Expired", Instant.now().minusSeconds(10));

        when(paymentRequestRepository.findByIdForUpdate(reqId)).thenReturn(Optional.of(pr));

        assertThatThrownBy(() -> paymentRequestService.acceptPaymentRequest(reqId, payerId))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.REQUEST_EXPIRED);
        assertThat(pr.getStatus()).isEqualTo(PaymentRequestStatus.EXPIRED);
    }

    @Test
    @DisplayName("declinePaymentRequest marks request DECLINED and emits outbox event")
    void testDeclineSuccess() {
        UUID reqId = UUID.randomUUID();
        PaymentRequest pr = new PaymentRequest(reqId, requesterId, payerId, new BigDecimal("100.00"), "Dinner", Instant.now().plusSeconds(60));

        when(paymentRequestRepository.findByIdForUpdate(reqId)).thenReturn(Optional.of(pr));
        when(paymentRequestRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        PaymentRequestResponse response = paymentRequestService.declinePaymentRequest(reqId, payerId);

        assertThat(response.status()).isEqualTo(PaymentRequestStatus.DECLINED);
        verify(outboxService).enqueue(any());
    }

    @Test
    @DisplayName("cancelPaymentRequest marks request CANCELLED by requester")
    void testCancelSuccess() {
        UUID reqId = UUID.randomUUID();
        PaymentRequest pr = new PaymentRequest(reqId, requesterId, payerId, new BigDecimal("100.00"), "Dinner", Instant.now().plusSeconds(60));

        when(paymentRequestRepository.findByIdForUpdate(reqId)).thenReturn(Optional.of(pr));
        when(paymentRequestRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        PaymentRequestResponse response = paymentRequestService.cancelPaymentRequest(reqId, requesterId);

        assertThat(response.status()).isEqualTo(PaymentRequestStatus.CANCELLED);
        verify(outboxService).enqueue(any());
    }

    @Test
    @DisplayName("createPaymentRequest expires stale overdue PENDING pair before creating a new request")
    void testCreateExpiresStalePendingPair() {
        CreatePaymentRequest request = new CreatePaymentRequest(payerId, new BigDecimal("75.00"), "New request");
        PaymentRequest stale = new PaymentRequest(
                UUID.randomUUID(), requesterId, payerId, new BigDecimal("50.00"), "Old", Instant.now().minusSeconds(10)
        );

        when(walletRepository.findByUserIdForUpdate(requesterId)).thenReturn(Optional.of(requesterWallet));
        when(walletRepository.findByUserId(payerId)).thenReturn(Optional.of(payerWallet));
        when(paymentRequestRepository.countByRequesterIdAndCreatedAtAfter(any(), any())).thenReturn(0L);
        when(paymentRequestRepository.findByRequesterIdAndPayerIdAndStatus(requesterId, payerId, PaymentRequestStatus.PENDING))
                .thenReturn(Optional.of(stale));
        when(paymentRequestRepository.saveAndFlush(any(PaymentRequest.class))).thenAnswer(i -> i.getArgument(0));

        PaymentRequestResponse response = paymentRequestService.createPaymentRequest(requesterId, request);

        assertThat(stale.getStatus()).isEqualTo(PaymentRequestStatus.EXPIRED);
        assertThat(response.status()).isEqualTo(PaymentRequestStatus.PENDING);
        assertThat(response.amount()).isEqualByComparingTo("75.00");
    }

    @Test
    @DisplayName("createPaymentRequest maps unique-index DataIntegrityViolationException to 409 INVALID_STATE_TRANSITION")
    void testCreateDuplicateRaceMapsTo409() {
        CreatePaymentRequest request = new CreatePaymentRequest(payerId, new BigDecimal("50.00"), "Race");

        when(walletRepository.findByUserIdForUpdate(requesterId)).thenReturn(Optional.of(requesterWallet));
        when(walletRepository.findByUserId(payerId)).thenReturn(Optional.of(payerWallet));
        when(paymentRequestRepository.countByRequesterIdAndCreatedAtAfter(any(), any())).thenReturn(0L);
        when(paymentRequestRepository.findByRequesterIdAndPayerIdAndStatus(requesterId, payerId, PaymentRequestStatus.PENDING))
                .thenReturn(Optional.empty());
        when(paymentRequestRepository.existsByRequesterIdAndPayerIdAndStatus(requesterId, payerId, PaymentRequestStatus.PENDING))
                .thenReturn(false);
        when(paymentRequestRepository.saveAndFlush(any(PaymentRequest.class)))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("idx_payment_requests_pending_pair"));

        assertThatThrownBy(() -> paymentRequestService.createPaymentRequest(requesterId, request))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.INVALID_STATE_TRANSITION);
    }
}
