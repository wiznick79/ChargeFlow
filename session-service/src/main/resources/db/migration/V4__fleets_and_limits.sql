-- Fleets, card owners and monthly spend limits (ADR 0011).

CREATE TABLE fleet (
    id            UUID PRIMARY KEY,
    name          TEXT NOT NULL UNIQUE,
    monthly_limit NUMERIC(12, 2) NULL CHECK (monthly_limit IS NULL OR monthly_limit >= 0),
    currency      CHAR(3),
    CONSTRAINT fleet_limit_has_currency CHECK (monthly_limit IS NULL OR currency IS NOT NULL)
);

-- LIMIT_REACHED is set and cleared only by the limit evaluator; BLOCKED is an operator decision.
ALTER TABLE auth_card DROP CONSTRAINT auth_card_status_check;
ALTER TABLE auth_card
    ADD CONSTRAINT auth_card_status_check CHECK (status IN ('ACCEPTED', 'BLOCKED', 'LIMIT_REACHED')),
    ADD COLUMN owner_name    TEXT,
    ADD COLUMN fleet_id      UUID REFERENCES fleet (id),
    ADD COLUMN monthly_limit NUMERIC(12, 2) NULL CHECK (monthly_limit IS NULL OR monthly_limit >= 0),
    ADD COLUMN currency      CHAR(3),
    ADD CONSTRAINT auth_card_limit_has_currency CHECK (monthly_limit IS NULL OR currency IS NOT NULL);

CREATE INDEX idx_auth_card_fleet ON auth_card (fleet_id) WHERE fleet_id IS NOT NULL;

-- Spend per card and calendar month (UTC), per currency: a CDR is counted only toward a limit in its own
-- currency, so amounts in different currencies are never added up.
CREATE TABLE card_spend (
    id_tag       TEXT           NOT NULL,
    period_start DATE           NOT NULL,
    currency     CHAR(3)        NOT NULL,
    amount       NUMERIC(12, 2) NOT NULL,
    PRIMARY KEY (id_tag, period_start, currency)
);

-- Idempotency: a CDR id is recorded in the same transaction that adds its amount to card_spend.
CREATE TABLE cdr_applied (
    cdr_id     UUID PRIMARY KEY,
    applied_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
