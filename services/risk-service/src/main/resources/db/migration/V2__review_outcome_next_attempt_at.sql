-- Flyway migration V2 for risk schema
-- M2: Persist exponential retry backoff across replicas and restarts in review_outcome_outbox.

ALTER TABLE review_outcome_outbox
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

DROP INDEX IF EXISTS idx_review_outcome_outbox_pending;

CREATE INDEX IF NOT EXISTS idx_review_outcome_outbox_pending
    ON review_outcome_outbox(next_attempt_at, created_at) WHERE delivered_at IS NULL;
