-- Flyway migration V1 for audit schema (append-only, hash-chained)
-- Reference: APPLICATION_CONCEPTION_PLAN V2.3 Sections 12.12, 16.6

CREATE SCHEMA IF NOT EXISTS audit;

-- 1. Single-row chain head locked with PESSIMISTIC_WRITE to serialize hash chain appends across replicas
CREATE TABLE IF NOT EXISTS audit_chain_head (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    last_hash VARCHAR(64) NOT NULL,
    last_seq BIGINT NOT NULL DEFAULT 0,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO audit_chain_head (id, last_hash, last_seq)
VALUES (1, '0000000000000000000000000000000000000000000000000000000000000000', 0)
ON CONFLICT (id) DO NOTHING;

-- 2. Append-only tamper-evident audit store
CREATE TABLE IF NOT EXISTS audit_events (
    id UUID PRIMARY KEY,
    chain_seq BIGINT NOT NULL UNIQUE,
    event_id UUID NOT NULL UNIQUE,
    occurred_at TIMESTAMPTZ NOT NULL,
    actor_id UUID,
    actor_role VARCHAR(32),
    actor_label VARCHAR(128),
    action VARCHAR(100) NOT NULL,
    resource_type VARCHAR(64),
    resource_id VARCHAR(128),
    correlation_id VARCHAR(128),
    details_json TEXT NOT NULL,
    prev_hash VARCHAR(64) NOT NULL,
    hash VARCHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_audit_events_actor_time
    ON audit_events(actor_id, occurred_at DESC);

CREATE INDEX IF NOT EXISTS idx_audit_events_action_time
    ON audit_events(action, occurred_at DESC);

CREATE INDEX IF NOT EXISTS idx_audit_events_resource
    ON audit_events(resource_type, resource_id);

CREATE INDEX IF NOT EXISTS idx_audit_events_occurred_at
    ON audit_events(occurred_at DESC);

-- 3. Database-level immutability guard (blocks UPDATE and DELETE on audit_events)
CREATE OR REPLACE FUNCTION prevent_audit_mutation()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'audit_events is append-only: % is not permitted', TG_OP;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS trg_audit_events_no_update ON audit_events;
CREATE TRIGGER trg_audit_events_no_update
    BEFORE UPDATE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION prevent_audit_mutation();

DROP TRIGGER IF EXISTS trg_audit_events_no_delete ON audit_events;
CREATE TRIGGER trg_audit_events_no_delete
    BEFORE DELETE ON audit_events
    FOR EACH ROW EXECUTE FUNCTION prevent_audit_mutation();

-- 4. Shared platform-starter outbox table (kept empty for audit-service; validates cleanly with OutboxPoller)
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
