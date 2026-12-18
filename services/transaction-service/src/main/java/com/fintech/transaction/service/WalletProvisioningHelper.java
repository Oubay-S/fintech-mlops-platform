package com.fintech.transaction.service;

import com.fintech.transaction.domain.LedgerEntry;
import com.fintech.transaction.domain.Wallet;
import com.fintech.transaction.repository.LedgerEntryRepository;
import com.fintech.transaction.repository.WalletRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Isolated helper for wallet provisioning.
 *
 * <p>Executes in its own {@code REQUIRES_NEW} transaction so a concurrent duplicate insert
 * (e.g. AMQP and HTTP fallback arriving together) rolls back only this inner transaction
 * without poisoning the caller's persistence context.
 */
@Component
public class WalletProvisioningHelper {

    private static final Logger log = LoggerFactory.getLogger(WalletProvisioningHelper.class);

    private final WalletRepository walletRepository;
    private final LedgerEntryRepository ledgerEntryRepository;

    public WalletProvisioningHelper(WalletRepository walletRepository, LedgerEntryRepository ledgerEntryRepository) {
        this.walletRepository = walletRepository;
        this.ledgerEntryRepository = ledgerEntryRepository;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean saveWalletAndTopupIfAbsent(Wallet wallet, LedgerEntry initialTopup) {
        try {
            walletRepository.saveAndFlush(wallet);
            if (initialTopup != null) {
                ledgerEntryRepository.saveAndFlush(initialTopup);
            }
            return true;
        } catch (DataIntegrityViolationException ex) {
            log.warn("Wallet for user {} already exists (duplicate key constraint), ignoring duplicate event",
                    wallet.getUserId());
            return false;
        }
    }
}
