package com.fintech.transaction.service;

import com.fintech.platform.error.BusinessException;
import com.fintech.platform.error.ErrorCode;
import com.fintech.transaction.domain.AccountKind;
import com.fintech.transaction.domain.AccountStatus;
import com.fintech.transaction.domain.LedgerEntry;
import com.fintech.transaction.domain.LedgerEntryType;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.dto.LedgerEntryResponse;
import com.fintech.transaction.dto.LedgerVerificationResponse;
import com.fintech.transaction.dto.UserRegisteredEvent;
import com.fintech.transaction.dto.WalletResponse;
import com.fintech.transaction.repository.LedgerEntryRepository;
import com.fintech.transaction.repository.WalletRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class WalletServiceTest {

    @Mock
    private WalletRepository walletRepository;

    @Mock
    private LedgerEntryRepository ledgerEntryRepository;

    private WalletProvisioningHelper provisioningHelper;
    private WalletService walletService;

    private UUID userId;
    private Wallet wallet;

    @BeforeEach
    void setUp() {
        provisioningHelper = new WalletProvisioningHelper(walletRepository, ledgerEntryRepository);
        walletService = new WalletService(walletRepository, ledgerEntryRepository, provisioningHelper);
        userId = UUID.randomUUID();
        wallet = new Wallet(
                UUID.randomUUID(),
                userId,
                new BigDecimal("1000.00"),
                new BigDecimal("200.00"),
                AccountStatus.ACTIVE,
                AccountKind.PERSONAL,
                "Alice"
        );
        ReflectionTestUtils.setField(walletService, "customerInitialBalance", new BigDecimal("1000000.00"));
        ReflectionTestUtils.setField(walletService, "agentInitialBalance", BigDecimal.ZERO);
    }

    @Test
    @DisplayName("getWalletByUserId returns valid response with available balance")
    void testGetWalletSuccess() {
        when(walletRepository.findByUserId(userId)).thenReturn(Optional.of(wallet));

        WalletResponse response = walletService.getWalletByUserId(userId);

        assertThat(response.userId()).isEqualTo(userId);
        assertThat(response.balance()).isEqualByComparingTo("1000.00");
        assertThat(response.heldAmount()).isEqualByComparingTo("200.00");
        assertThat(response.availableBalance()).isEqualByComparingTo("800.00");
    }

    @Test
    @DisplayName("getWalletByUserId throws PROVISIONING when wallet missing")
    void testGetWalletMissing() {
        when(walletRepository.findByUserId(userId)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> walletService.getWalletByUserId(userId))
                .isInstanceOf(BusinessException.class)
                .hasFieldOrPropertyWithValue("errorCode", ErrorCode.PROVISIONING);
    }

    @Test
    @DisplayName("topUpWallet updates balance and adds TOPUP ledger entry")
    void testTopUpWalletSuccess() {
        when(walletRepository.findByUserIdForUpdate(userId)).thenReturn(Optional.of(wallet));
        when(walletRepository.save(any(Wallet.class))).thenAnswer(i -> i.getArgument(0));

        WalletResponse response = walletService.topUpWallet(userId, new BigDecimal("500.00"), "Deposit");

        assertThat(response.balance()).isEqualByComparingTo("1500.00");
        verify(ledgerEntryRepository).save(any(LedgerEntry.class));
    }

    @Test
    @DisplayName("verifyLedger validates invariants I1, I2, and I3 successfully")
    void testVerifyLedgerValid() {
        when(walletRepository.findAll()).thenReturn(List.of(wallet));
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.TOPUP))
                .thenReturn(new BigDecimal("1000.00"));
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.CREDIT))
                .thenReturn(BigDecimal.ZERO);
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.DEBIT))
                .thenReturn(BigDecimal.ZERO);
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.HOLD))
                .thenReturn(new BigDecimal("200.00"));
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.RELEASE))
                .thenReturn(BigDecimal.ZERO);
        when(ledgerEntryRepository.sumAmountByType(LedgerEntryType.TOPUP))
                .thenReturn(new BigDecimal("1000.00"));

        LedgerVerificationResponse response = walletService.verifyLedger();

        assertThat(response.status()).isEqualTo("VALID");
        assertThat(response.violations()).isEmpty();
    }

    @Test
    @DisplayName("verifyLedger detects invariant violations when corrupted")
    void testVerifyLedgerViolation() {
        when(walletRepository.findAll()).thenReturn(List.of(wallet));
        // Ledger says balance should be 500, but wallet has 1000
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.TOPUP))
                .thenReturn(new BigDecimal("500.00"));
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.CREDIT))
                .thenReturn(BigDecimal.ZERO);
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.DEBIT))
                .thenReturn(BigDecimal.ZERO);
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.HOLD))
                .thenReturn(new BigDecimal("200.00"));
        when(ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.RELEASE))
                .thenReturn(BigDecimal.ZERO);
        when(ledgerEntryRepository.sumAmountByType(LedgerEntryType.TOPUP))
                .thenReturn(new BigDecimal("500.00"));

        LedgerVerificationResponse response = walletService.verifyLedger();

        assertThat(response.status()).isEqualTo("VIOLATIONS_DETECTED");
        assertThat(response.violations()).isNotEmpty();
    }

    @Test
    @DisplayName("provisionWallet creates wallet for CUSTOMER with initial balance")
    void testProvisionWalletCustomer() {
        UUID newUserId = UUID.randomUUID();
        UserRegisteredEvent event = new UserRegisteredEvent(
                newUserId, "cust@test.com", "customer1", "+123", "CUSTOMER", "PERSONAL", "Cust One", Instant.now()
        );
        when(walletRepository.existsByUserId(newUserId)).thenReturn(false);
        when(walletRepository.saveAndFlush(any(Wallet.class))).thenAnswer(i -> i.getArgument(0));

        walletService.provisionWallet(event);

        verify(walletRepository).saveAndFlush(any(Wallet.class));
        verify(ledgerEntryRepository).saveAndFlush(any(LedgerEntry.class));
    }

    @Test
    @DisplayName("provisionWallet sets zero initial balance when role is AGENT even if accountKind is PERSONAL")
    void testProvisionWalletAgentByRole() {
        UUID agentId = UUID.randomUUID();
        UserRegisteredEvent event = new UserRegisteredEvent(
                agentId, "agent@test.com", "agent1", "+123", "AGENT", "PERSONAL", "Cash Agent", Instant.now()
        );
        when(walletRepository.existsByUserId(agentId)).thenReturn(false);
        when(walletRepository.saveAndFlush(any(Wallet.class))).thenAnswer(i -> i.getArgument(0));

        walletService.provisionWallet(event);

        ArgumentCaptor<Wallet> captor = ArgumentCaptor.forClass(Wallet.class);
        verify(walletRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getOwnerKind()).isEqualTo(AccountKind.AGENT);
        assertThat(captor.getValue().getBalance()).isEqualByComparingTo("0.00");
        verify(ledgerEntryRepository, never()).saveAndFlush(any(LedgerEntry.class));
    }

    @Test
    @DisplayName("provisionWallet skips wallet creation for staff (ADMIN, ANALYST)")
    void testProvisionWalletStaff() {
        UUID staffId = UUID.randomUUID();
        UserRegisteredEvent event = new UserRegisteredEvent(
                staffId, "staff@test.com", "admin1", "+123", "ADMIN", "PERSONAL", "Admin One", Instant.now()
        );

        walletService.provisionWallet(event);

        verify(walletRepository, never()).save(any(Wallet.class));
    }

    @Test
    @DisplayName("lockWalletsInAscendingOrder locks in lexicographical UUID order")
    void testLockOrder() {
        UUID id1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID id2 = UUID.fromString("00000000-0000-0000-0000-000000000002");

        Wallet w1 = new Wallet(id1, UUID.randomUUID(), BigDecimal.ZERO, BigDecimal.ZERO, AccountStatus.ACTIVE, AccountKind.PERSONAL, "1");
        Wallet w2 = new Wallet(id2, UUID.randomUUID(), BigDecimal.ZERO, BigDecimal.ZERO, AccountStatus.ACTIVE, AccountKind.PERSONAL, "2");

        when(walletRepository.findByIdForUpdate(id1)).thenReturn(Optional.of(w1));
        when(walletRepository.findByIdForUpdate(id2)).thenReturn(Optional.of(w2));

        // Call with inverted order (id2, id1)
        WalletService.LockedWallets locked = walletService.lockWalletsInAscendingOrder(id2, id1);

        assertThat(locked.walletA().getId()).isEqualTo(id2);
        assertThat(locked.walletB().getId()).isEqualTo(id1);
        verify(walletRepository).findByIdForUpdate(id1);
        verify(walletRepository).findByIdForUpdate(id2);
    }
}
