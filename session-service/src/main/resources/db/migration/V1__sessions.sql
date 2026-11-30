-- Owned by session-service. Runs in the `session` schema (spring.flyway.default-schema).

-- One row per OCPP transaction, identified by the natural key (station_id, transaction_id).
--   ACTIVE      started, not yet stopped
--   COMPLETED   started and stopped; energy_wh is final
--   INCOMPLETE  a stop was seen but the start never was (yet); started_at/meter_start_wh are NULL
CREATE TABLE charging_session (
    id             UUID PRIMARY KEY,
    station_id     TEXT        NOT NULL,
    transaction_id BIGINT      NOT NULL,
    connector_id   INTEGER,
    id_tag         TEXT,
    status         TEXT        NOT NULL CHECK (status IN ('ACTIVE', 'COMPLETED', 'INCOMPLETE')),
    started_at     TIMESTAMPTZ,
    stopped_at     TIMESTAMPTZ,
    meter_start_wh BIGINT,
    meter_stop_wh  BIGINT,
    energy_wh      BIGINT CHECK (energy_wh IS NULL OR energy_wh >= 0),
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_charging_session_station_tx UNIQUE (station_id, transaction_id)
);

-- API access patterns: sessions per station over time, all sessions over time, open sessions.
CREATE INDEX idx_charging_session_station_started ON charging_session (station_id, started_at DESC);
CREATE INDEX idx_charging_session_started ON charging_session (started_at DESC);
CREATE INDEX idx_charging_session_unfinished ON charging_session (status) WHERE status <> 'COMPLETED';

-- Idempotency: every consumed event id is recorded in the same transaction that applies it.
CREATE TABLE processed_event (
    event_id     UUID PRIMARY KEY,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE auth_card (
    id_tag TEXT PRIMARY KEY,
    status TEXT NOT NULL CHECK (status IN ('ACCEPTED', 'BLOCKED'))
);
