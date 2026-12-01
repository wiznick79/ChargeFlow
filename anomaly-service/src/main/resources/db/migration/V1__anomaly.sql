-- Owned by anomaly-service. Runs in the `anomaly` schema (spring.flyway.default-schema).

-- The sessions seen so far: the history the overlap rule reads. One row per session; a replay with
-- another event id cannot add a second one. Unbounded for now (retention is out of scope, ADR 0013).
CREATE TABLE seen_session (
    session_id        UUID        PRIMARY KEY,
    event_id          UUID        NOT NULL,
    station_id        TEXT        NOT NULL,
    id_tag            TEXT,
    started_at        TIMESTAMPTZ NOT NULL,
    stopped_at        TIMESTAMPTZ NOT NULL,
    charging_ended_at TIMESTAMPTZ,
    energy_wh         BIGINT      NOT NULL CHECK (energy_wh >= 0)
);
-- "the same card, around this time" (partial: sessions without a card are never compared)
CREATE INDEX idx_seen_session_card_time ON seen_session (id_tag, started_at, stopped_at) WHERE id_tag IS NOT NULL;

-- At most one finding per session and rule: what makes a replay harmless.
-- `explanation` is reserved for a human-readable text added later; the rules do not write it.
CREATE TABLE anomaly (
    id          UUID        PRIMARY KEY,
    session_id  UUID        NOT NULL,
    rule        TEXT        NOT NULL,
    severity    TEXT        NOT NULL,
    detail      JSONB       NOT NULL,
    detected_at TIMESTAMPTZ NOT NULL,
    explanation TEXT,
    CONSTRAINT uq_anomaly_session_rule UNIQUE (session_id, rule)
);
CREATE INDEX idx_anomaly_detected_at ON anomaly (detected_at DESC);
CREATE INDEX idx_anomaly_rule_detected_at ON anomaly (rule, detected_at DESC);

-- Idempotency: every consumed event id is recorded in the transaction that applies it.
CREATE TABLE processed_event (
    event_id     UUID PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
