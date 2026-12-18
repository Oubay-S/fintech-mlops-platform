-- Flyway migration V2: ledger integrity CHECK constraints and safe idempotency crash recovery
-- Issue #54: enforce non-negative wallet balances, valid holds, positive amounts, and link idempotency keys to transfers.

-- 1. Wallet invariants
ALTER TABLE wallets
    ADD CONSTRAINT chk_wallets_balance_non_negative CHECK (balance >= 0),
    ADD CONSTRAINT chk_wallets_held_non_negative CHECK (held_amount >= 0),
    ADD CONSTRAINT chk_wallets_held_lte_balance CHECK (held_amount <= balance);

-- 2. Positive monetary amounts
ALTER TABLE transfers
    ADD CONSTRAINT chk_transfers_amount_positive CHECK (amount > 0);

ALTER TABLE payment_requests
    ADD CONSTRAINT chk_payment_requests_amount_positive CHECK (amount > 0);

ALTER TABLE ledger_entries
    ADD CONSTRAINT chk_ledger_entries_amount_positive CHECK (amount > 0);

-- 3. Link idempotency records to committed Tx1 transfers for safe crash recovery
ALTER TABLE idempotency_keys
    ADD COLUMN IF NOT EXISTS transfer_id UUID;

CREATE INDEX IF NOT EXISTS idx_idempotency_keys_transfer_id
    ON idempotency_keys(transfer_id) WHERE transfer_id IS NOT NULL;
