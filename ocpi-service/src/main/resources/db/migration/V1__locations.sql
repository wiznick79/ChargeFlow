-- Owned by ocpi-service. Runs in the `ocpi` schema (spring.flyway.default-schema).
-- Where a station is, for OCPI Locations. OCPP 1.6 stations do not report their address or position,
-- so this is operator data (ADR 0012). The station id is the OCPI location id.
CREATE TABLE station_location (
    station_id   TEXT          PRIMARY KEY CHECK (length(station_id) <= 36),
    name         TEXT,
    address      TEXT          NOT NULL CHECK (length(address) <= 45),
    city         TEXT          NOT NULL CHECK (length(city) <= 45),
    postal_code  TEXT,
    country      CHAR(3)       NOT NULL,                          -- ISO 3166-1 alpha-3
    latitude     NUMERIC(9, 6) NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude    NUMERIC(9, 6) NOT NULL CHECK (longitude BETWEEN -180 AND 180),
    time_zone    TEXT          NOT NULL,                          -- IANA, e.g. Europe/Berlin
    last_updated TIMESTAMPTZ   NOT NULL DEFAULT now()
);
-- GET /ocpi/cpo/2.2.1/locations filters and sorts by last_updated.
CREATE INDEX idx_station_location_last_updated ON station_location (last_updated, station_id);
