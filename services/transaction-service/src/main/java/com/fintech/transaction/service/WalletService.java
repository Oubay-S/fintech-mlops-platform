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
import com.fintech.transaction.metrics.TransactionMetrics;
import com.fintech.transaction.repository.LedgerEntryRepository;
import com.fintech.transaction.repository.WalletRepository;
import jakarta.persistence.LockTimeoutException;
import jakarta.persistence.PessimisticLockException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class WalletService {

    private static final Logger log = LoggerFactory.getLogger(WalletService.class);

    private final WalletRepository walletRepository;
    private final LedgerEntryRepository ledgerEntryRepository;
    private final WalletProvisioningHelper provisioningHelper;
    private final TransactionMetrics metrics;

    @Value("${app.wallet.initial-balance.customer:1000000.00}")
    private BigDecimal customerInitialBalance;

    @Value("${app.wallet.initial-balance.agent:0.00}")
    private BigDecimal agentInitialBalance;

    public WalletService(WalletRepository walletRepository,
                         LedgerEntryRepository ledgerEntryRepository,
                         WalletProvisioningHelper provisioningHelper) {
        this.walletRepository = walletRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.provisioningHelper = provisioningHelper;
        this.metrics = null;
    }

    @Autowired
    public WalletService(WalletRepository walletRepository,
                         LedgerEntryRepository ledgerEntryRepository,
                         WalletProvisioningHelper provisioningHelper,
                         ObjectProvider<TransactionMetrics> metricsProvider) {
        this.walletRepository = walletRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
        this.provisioningHelper = provisioningHelper;
        this.metrics = metricsProvider != null ? metricsProvider.getIfAvailable() : null;
    }

    @Transactional(readOnly = true)
    public WalletResponse getWalletByUserId(UUID userId) {
        Wallet wallet = walletRepository.findByUserId(userId)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.PROVISIONING,
                        "Wallet is being provisioned or not found for user: " + userId
                ));
        return WalletResponse.from(wallet);
    }

    @Transactional(readOnly = true)
    public Page<LedgerEntryResponse> getLedgerByUserId(UUID userId, Pageable pageable) {
        Wallet wallet = walletRepository.findByUserId(userId)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.PROVISIONING,
                        "Wallet not found for user: " + userId
                ));
        return ledgerEntryRepository.findByWalletIdOrderByCreatedAtDesc(wallet.getId(), pageable)
                .map(LedgerEntryResponse::from);
    }

    /**
     * Top-up customer or agent wallet with simulated currency (Admin operation).
     */
    @Transactional
    public WalletResponse topUpWallet(UUID userId, BigDecimal amount, String note) {
        if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BusinessException(ErrorCode.VALIDATION_FAILED, "Top-up amount must be positive");
        }

        Wallet wallet = walletRepository.findByUserIdForUpdate(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Target wallet not found for user: " + userId));

        BigDecimal newBalance = wallet.getBalance().add(amount).setScale(2, RoundingMode.HALF_UP);
        wallet.setBalance(newBalance);
        wallet = walletRepository.save(wallet);

        LedgerEntry entry = new LedgerEntry(
                UUID.randomUUID(),
                wallet,
                null,
                LedgerEntryType.TOPUP,
                amount,
                wallet.getBalance(),
                wallet.getHeldAmount()
        );
        ledgerEntryRepository.save(entry);

        log.info("Admin topped up wallet {} (user {}) with amount {}. New balance: {}",
                wallet.getId(), userId, amount, wallet.getBalance());

        return WalletResponse.from(wallet);
    }

    /**
     * Verifies double-entry ledger invariants under a consistent REPEATABLE_READ snapshot:
     * Invariant I1: balance = sum(TOPUP + CREDIT - DEBIT) per wallet
     * Invariant I2: held_amount = sum(HOLD - RELEASE) per wallet
     * Invariant I3: sum(all balances) = sum(all TOPUP entries) platform-wide
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public LedgerVerificationResponse verifyLedger() {
        List<Wallet> allWallets = walletRepository.findAll();
        List<String> violations = new ArrayList<>();

        BigDecimal totalBalances = BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);

        for (Wallet wallet : allWallets) {
            totalBalances = totalBalances.add(wallet.getBalance());

            BigDecimal topup = ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.TOPUP);
            BigDecimal credit = ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.CREDIT);
            BigDecimal debit = ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.DEBIT);
            BigDecimal hold = ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.HOLD);
            BigDecimal release = ledgerEntryRepository.sumAmountByWalletIdAndType(wallet.getId(), LedgerEntryType.RELEASE);

            // Invariant I1 check
            BigDecimal expectedBalance = topup.add(credit).subtract(debit).setScale(2, RoundingMode.HALF_UP);
            if (wallet.getBalance().compareTo(expectedBalance) != 0) {
                violations.add(String.format("Invariant I1 violation for wallet %s: actual balance=%s, expected ledger sum=%s",
                        wallet.getId(), wallet.getBalance(), expectedBalance));
            }

            // Invariant I2 check
            BigDecimal expectedHeld = hold.subtract(release).setScale(2, RoundingMode.HALF_UP);
            if (wallet.getHeldAmount().compareTo(expectedHeld) != 0) {
                violations.add(String.format("Invariant I2 violation for wallet %s: actual held=%s, expected ledger sum=%s",
                        wallet.getId(), wallet.getHeldAmount(), expectedHeld));
            }
        }

        // Invariant I3 check
        BigDecimal totalTopups = ledgerEntryRepository.sumAmountByType(LedgerEntryType.TOPUP).setScale(2, RoundingMode.HALF_UP);
        if (totalBalances.compareTo(totalTopups) != 0) {
            violations.add(String.format("Invariant I3 violation: total system balances=%s, total top-ups=%s",
                    totalBalances, totalTopups));
        }

        if (violations.isEmpty()) {
            return LedgerVerificationResponse.valid(totalBalances, totalTopups);
        } else {
            log.warn("Ledger verification detected {} violation(s): {}", violations.size(), violations);
            return LedgerVerificationResponse.violations(totalBalances, totalTopups, violations);
        }
    }

    /**
     * Provision new wallet upon UserRegistered event from auth-service.
     * Idempotent by user ID. Staff (ANALYST, ADMIN) get no wallet.
     */
    @Transactional
    public void provisionWallet(UserRegisteredEvent event) {
        if (event == null || event.userId() == null) {
            return;
        }

        String role = event.role() != null ? event.role().toUpperCase() : "CUSTOMER";
        if ("ADMIN".equals(role) || "ANALYST".equals(role)) {
            log.debug("User {} has role {}: skipping wallet creation (staff accounts have no wallets)", event.userId(), role);
            return;
        }

        if (walletRepository.existsByUserId(event.userId())) {
            log.debug("Wallet for user {} already exists, ignoring duplicate provisioning event", event.userId());
            return;
        }

        AccountKind kind = AccountKind.PERSONAL;
        if ("AGENT".equals(role) || "AGENT".equalsIgnoreCase(event.accountKind())) {
            kind = AccountKind.AGENT;
        } else if (event.accountKind() != null) {
            try {
                kind = AccountKind.valueOf(event.accountKind().toUpperCase());
            } catch (IllegalArgumentException ignored) {
            }
        }

        BigDecimal initialBalance = (kind == AccountKind.AGENT) ? agentInitialBalance : customerInitialBalance;
        if (initialBalance == null) {
            initialBalance = BigDecimal.ZERO;
        }
        initialBalance = initialBalance.setScale(2, RoundingMode.HALF_UP);

        Wallet wallet = new Wallet(
                UUID.randomUUID(),
                event.userId(),
                initialBalance,
                BigDecimal.ZERO,
                AccountStatus.ACTIVE,
                kind,
                event.displayName() != null ? event.displayName() : event.username()
        );

        LedgerEntry initialTopup = null;
        if (initialBalance.compareTo(BigDecimal.ZERO) > 0) {
            initialTopup = new LedgerEntry(
                    UUID.randomUUID(),
                    wallet,
                    null,
                    LedgerEntryType.TOPUP,
                    initialBalance,
                    initialBalance,
                    BigDecimal.ZERO
            );
        }

        boolean created = provisioningHelper.saveWalletAndTopupIfAbsent(wallet, initialTopup);
        if (created) {
            log.info("Provisioned wallet {} for user {} with kind {} and initial balance {}",
                    wallet.getId(), event.userId(), kind, initialBalance);
        }
    }

    /**
     * Updates only owner_display_name via targeted SQL update so concurrent balance/hold
     * mutations on the wallet are never overwritten by stale entity state.
     */
    @Transactional
    public void updateOwnerDisplayName(UUID userId, String displayName) {
        int updated = walletRepository.updateOwnerDisplayNameByUserId(userId, displayName, Instant.now());
        if (updated > 0) {
            log.debug("Updated owner display name for user {} to '{}'", userId, displayName);
        }
    }

    /**
     * Updates only owner_status via targeted SQL update so concurrent balance/hold
     * mutations on the wallet are never overwritten by stale entity state.
     */
    @Transactional
    public void updateOwnerStatus(UUID userId, AccountStatus status) {
        int updated = walletRepository.updateOwnerStatusByUserId(userId, status, Instant.now());
        if (updated > 0) {
            log.info("Updated owner status for user {} to {}", userId, status);
        }
    }

    /**
     * Concurrency helper: Locks two wallets in ascending UUID order to prevent deadlocks.
     */
    public record LockedWallets(Wallet walletA, Wallet walletB) {
    }

    @Transactional
    public LockedWallets lockWalletsInAscendingOrder(UUID walletId1, UUID walletId2) {
        Objects.requireNonNull(walletId1, "walletId1 must not be null");
        Objects.requireNonNull(walletId2, "walletId2 must not be null");

        if (walletId1.equals(walletId2)) {
            Wallet single = lockWalletById(walletId1);
            return new LockedWallets(single, single);
        }

        UUID firstId = walletId1.compareTo(walletId2) < 0 ? walletId1 : walletId2;
        UUID secondId = walletId1.compareTo(walletId2) < 0 ? walletId2 : walletId1;

        Wallet first = lockWalletById(firstId);
        Wallet second = lockWalletById(secondId);

        Wallet w1 = walletId1.equals(firstId) ? first : second;
        Wallet w2 = walletId2.equals(firstId) ? first : second;
        return new LockedWallets(w1, w2);
    }

    private Wallet lockWalletById(UUID walletId) {
        long startNanos = System.nanoTime();
        try {
            Wallet wallet = walletRepository.findByIdForUpdate(walletId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "Wallet not found: " + walletId));
            recordLockWait(startNanos, "acquired");
            return wallet;
        } catch (PessimisticLockException | LockTimeoutException | PessimisticLockingFailureException ex) {
            recordLockWait(startNanos, "timeout");
            throw ex;
        }
    }

    private void recordLockWait(long startNanos, String outcome) {
        if (metrics != null) {
            metrics.recordWalletLockWait(Duration.ofNanos(System.nanoTime() - startNanos), outcome);
        }
    }
}
