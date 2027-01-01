-- Flyway migration V3: persist pre-hold wallet balance snapshots on transfers
-- so StuckTransferReconciler sends exact original balances to risk-service
-- even if other transfers modified the wallets in the meantime (Issue #79).

ALTER TABLE transaction.transfers
    ADD COLUMN IF NOT EXISTS sender_old_balance NUMERIC(19, 2),
    ADD COLUMN IF NOT EXISTS receiver_old_balance NUMERIC(19, 2);
