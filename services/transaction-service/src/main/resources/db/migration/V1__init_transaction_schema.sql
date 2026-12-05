-- Flyway migration for transaction schema
-- Reference: APPLICATION_CONCEPTION_PLAN V2.3 Section 11 & Section 14

CREATE SCHEMA IF NOT EXISTS transaction;

-- 1. Wallets table (one per customer or cash agent)
CREATE TABLE IF NOT EXISTS wallets (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL UNIQUE,
    balance NUMERIC(19, 2) NOT NULL DEFAULT 0.00,
    held_amount NUMERIC(19, 2) NOT NULL DEFAULT 0.00,
    owner_status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    owner_kind VARCHAR(32) NOT NULL DEFAULT 'PERSONAL',
    owner_display_name VARCHAR(255),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_wallets_user_id ON wallets(user_id);
CREATE INDEX IF NOT EXISTS idx_wallets_owner_kind_status ON wallets(owner_kind, owner_status);

-- 2. Transfers table
CREATE TABLE IF NOT EXISTS transfers (
    id UUID PRIMARY KEY,
    sender_id UUID NOT NULL,
    receiver_id UUID NOT NULL,
    amount NUMERIC(19, 2) NOT NULL,
    type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    rejection_reason VARCHAR(64),
    decision_id UUID,
    payment_request_id UUID,
    degraded BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_transfers_sender ON transfers(sender_id);
CREATE INDEX IF NOT EXISTS idx_transfers_receiver ON transfers(receiver_id);
CREATE INDEX IF NOT EXISTS idx_transfers_status_updated ON transfers(status, updated_at);

-- 3. Append-only ledger entries (invariants I1-I3)
CREATE TABLE IF NOT EXISTS ledger_entries (
    id UUID PRIMARY KEY,
    wallet_id UUID NOT NULL REFERENCES wallets(id),
    transfer_id UUID REFERENCES transfers(id),
    type VARCHAR(32) NOT NULL,
    amount NUMERIC(19, 2) NOT NULL,
    balance_after NUMERIC(19, 2) NOT NULL,
    held_after NUMERIC(19, 2) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_ledger_wallet_created ON ledger_entries(wallet_id, created_at);
CREATE INDEX IF NOT EXISTS idx_ledger_transfer_id ON ledger_entries(transfer_id);

-- 4. Payment requests table (live request with TTL)
CREATE TABLE IF NOT EXISTS payment_requests (
    id UUID PRIMARY KEY,
    requester_id UUID NOT NULL,
    payer_id UUID NOT NULL,
    amount NUMERIC(19, 2) NOT NULL,
    note VARCHAR(255),
    status VARCHAR(32) NOT NULL,
    transfer_id UUID REFERENCES transfers(id),
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_payment_requests_pending_pair 
    ON payment_requests(requester_id, payer_id) WHERE status = 'PENDING';
CREATE INDEX IF NOT EXISTS idx_payment_requests_payer_status ON payment_requests(payer_id, status);
CREATE INDEX IF NOT EXISTS idx_payment_requests_requester_status ON payment_requests(requester_id, status);

-- 5. Idempotency keys table
CREATE TABLE IF NOT EXISTS idempotency_keys (
    "key" UUID NOT NULL,
    user_id UUID NOT NULL,
    endpoint VARCHAR(255) NOT NULL,
    request_hash TEXT NOT NULL,
    response_status INTEGER,
    response_body TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY ("key", user_id, endpoint)
);

CREATE INDEX IF NOT EXISTS idx_idempotency_keys_created_at ON idempotency_keys(created_at);

-- 6. Outbox table for transactional outbox pattern (platform-starter)
CREATE TABLE IF NOT EXISTS outbox (
    id BIGSERIAL PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    type VARCHAR(100) NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    delivered_at TIMESTAMPTZ,
    attempts INT NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_outbox_pending 
    ON outbox(created_at) WHERE delivered_at IS NULL;
