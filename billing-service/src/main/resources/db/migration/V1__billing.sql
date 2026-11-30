-- Owned by billing-service. Runs in the `billing` schema (spring.flyway.default-schema).
-- Money is always NUMERIC with an explicit scale, never floating point.

-- A tariff is immutable once published; changes are new rows with a higher version.
-- The tariff that applies to a session is the one with the latest valid_from <= session start.
CREATE TABLE tariff (
    id               BIGSERIAL PRIMARY KEY,
    version          INTEGER        NOT NULL UNIQUE,
    price_per_kwh    NUMERIC(10, 4) NOT NULL CHECK (price_per_kwh >= 0),
    start_fee        NUMERIC(10, 2) NOT NULL DEFAULT 0 CHECK (start_fee >= 0),
    idle_fee_per_min NUMERIC(10, 4) NOT NULL DEFAULT 0 CHECK (idle_fee_per_min >= 0),
    currency         CHAR(3)        NOT NULL,
    valid_from       TIMESTAMPTZ    NOT NULL
);
CREATE INDEX idx_tariff_valid_from ON tariff (valid_from DESC);

-- One CDR per session. The UNIQUE constraint on session_id is what makes replays harmless:
-- a second attempt to bill the same session cannot insert a row.
CREATE TABLE charge_detail_record (
    id             UUID PRIMARY KEY,
    session_id     UUID           NOT NULL,
    station_id     TEXT           NOT NULL,
    id_tag         TEXT,
    started_at     TIMESTAMPTZ    NOT NULL,
    stopped_at     TIMESTAMPTZ    NOT NULL,
    energy_wh      BIGINT         NOT NULL CHECK (energy_wh >= 0),
    idle_minutes   INTEGER        NOT NULL CHECK (idle_minutes >= 0),
    energy_amount  NUMERIC(12, 2) NOT NULL,
    start_fee      NUMERIC(12, 2) NOT NULL,
    idle_fee       NUMERIC(12, 2) NOT NULL,
    amount         NUMERIC(12, 2) NOT NULL,
    currency       CHAR(3)        NOT NULL,
    tariff_version INTEGER        NOT NULL REFERENCES tariff (version),
    created_at     TIMESTAMPTZ    NOT NULL DEFAULT now(),
    CONSTRAINT uq_cdr_session UNIQUE (session_id),
    CONSTRAINT ck_cdr_total CHECK (amount = energy_amount + start_fee + idle_fee)
);
CREATE INDEX idx_cdr_created_at ON charge_detail_record (created_at DESC);
CREATE INDEX idx_cdr_station_stopped ON charge_detail_record (station_id, stopped_at DESC);

-- Transactional outbox: written in the same transaction as the CDR, relayed to Kafka afterwards.
CREATE TABLE outbox (
    id           BIGSERIAL PRIMARY KEY,
    topic        TEXT        NOT NULL,
    msg_key      TEXT        NOT NULL,
    payload      TEXT        NOT NULL,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);
CREATE INDEX idx_outbox_unpublished ON outbox (id) WHERE published_at IS NULL;
