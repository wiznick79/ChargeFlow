-- One Postgres instance, one schema per owning service (Phase 1). Tables are created by each
-- service's Flyway migrations; only the empty schemas are created here.
CREATE SCHEMA IF NOT EXISTS session;
CREATE SCHEMA IF NOT EXISTS billing;
