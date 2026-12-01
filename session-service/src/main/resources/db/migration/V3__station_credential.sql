-- Credentials of charging stations (OCPP security profile 1). Only the SHA-256 of the secret is
-- stored; the plain secret is shown once when it is created or rotated. See ADR 0010.
CREATE TABLE station_credential (
    station_id    TEXT PRIMARY KEY,
    secret_sha256 CHAR(64) NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);
