-- Flyway migration V1 for risk schema
-- Reference: APPLICATION_CONCEPTION_PLAN V2.3 Sections 11.6, 11.7, 11.8, 13.3, 13.4, 15.2

CREATE SCHEMA IF NOT EXISTS risk;

-- 1. Decisions table (idempotent per transfer subject_id)
CREATE TABLE IF NOT EXISTS decisions (
    id UUID PRIMARY KEY,
    subject_type VARCHAR(32) NOT NULL DEFAULT 'TRANSFER',
    subject_id UUID NOT NULL UNIQUE,
    sender_id UUID NOT NULL,
    receiver_id UUID NOT NULL,
    amount NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    transfer_type VARCHAR(32) NOT NULL,
    balance_ratio NUMERIC(10, 6),
    features_json TEXT NOT NULL,
    ml_probability NUMERIC(10, 6),
    ml_uncertainty NUMERIC(10, 6),
    ml_prediction_set VARCHAR(64),
    ml_model_name VARCHAR(128),
    ml_model_version VARCHAR(64),
    ml_explanations_json TEXT,
    ml_inference_ms NUMERIC(10, 3),
    degraded BOOLEAN NOT NULL DEFAULT FALSE,
    scored BOOLEAN NOT NULL DEFAULT FALSE,
    decision VARCHAR(32) NOT NULL,
    reason_code VARCHAR(64),
    policy_version VARCHAR(32) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_decisions_created_at ON decisions(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_decisions_decision_reason ON decisions(decision, reason_code);

-- 2. Human review cases table
CREATE TABLE IF NOT EXISTS review_cases (
    id UUID PRIMARY KEY,
    decision_id UUID NOT NULL UNIQUE REFERENCES decisions(id),
    transfer_id UUID NOT NULL UNIQUE,
    sender_id UUID NOT NULL,
    receiver_id UUID NOT NULL,
    amount NUMERIC(19, 2) NOT NULL CHECK (amount > 0),
    transfer_type VARCHAR(32) NOT NULL,
    status VARCHAR(32) NOT NULL,
    priority INTEGER NOT NULL DEFAULT 0,
    snapshot_json TEXT NOT NULL,
    snapshot_partial BOOLEAN NOT NULL DEFAULT FALSE,
    claimed_by UUID,
    claimed_at TIMESTAMPTZ,
    deadline TIMESTAMPTZ NOT NULL,
    resolved_by UUID,
    resolution VARCHAR(32),
    resolution_reason TEXT,
    resolved_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_review_cases_queue ON review_cases(status, priority DESC, deadline ASC);
CREATE INDEX IF NOT EXISTS idx_review_cases_claimed_at ON review_cases(status, claimed_at);
CREATE INDEX IF NOT EXISTS idx_review_cases_resolved_by ON review_cases(resolved_by, resolved_at DESC);

-- 3. Immutable analyst case access audit log
CREATE TABLE IF NOT EXISTS case_access_log (
    id UUID PRIMARY KEY,
    case_id UUID NOT NULL REFERENCES review_cases(id),
    analyst_id UUID NOT NULL,
    accessed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_case_access_log_case ON case_access_log(case_id, accessed_at DESC);

-- 4. Dedicated transactional HTTP command outbox for review-outcome delivery to transaction-service
CREATE TABLE IF NOT EXISTS review_outcome_outbox (
    id BIGSERIAL PRIMARY KEY,
    event_id UUID NOT NULL UNIQUE,
    transfer_id UUID NOT NULL,
    case_id UUID NOT NULL,
    outcome VARCHAR(32) NOT NULL,
    correlation_id VARCHAR(128),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    delivered_at TIMESTAMPTZ,
    attempts INT NOT NULL DEFAULT 0
);

CREATE INDEX IF NOT EXISTS idx_review_outcome_outbox_pending
    ON review_outcome_outbox(created_at) WHERE delivered_at IS NULL;

-- 5. Shared platform-starter outbox table for domain events (RabbitMQ fintech.events)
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
