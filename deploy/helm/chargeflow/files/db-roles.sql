-- One login role per database service (ADR 0021), run by the db-roles Job as the server administrator.
-- Idempotent: every sync runs it again. psql variables (-v) carry the five passwords:
--   pw_session, pw_billing, pw_ocpi, pw_anomaly, pw_dashboard
--
--   chargeflow_session    owns schema session    (Flyway migrations, reads and writes)
--   chargeflow_billing    owns schema billing
--   chargeflow_ocpi       owns schema ocpi; reads session and billing (ADR 0012)
--   chargeflow_anomaly    owns schema anomaly
--   chargeflow_dashboard  reads session, billing, ocpi and anomaly; every transaction read-only (ADR 0005)
--
-- No role can create roles, databases or schemas, or touch another service's schema. On Azure the
-- administrator is not a superuser: it holds CREATEROLE, so it creates these roles and, being a member of
-- the four owner roles (granted below), can move ownership to them and set their default privileges.
-- Roles it creates are NOSUPERUSER, NOCREATEDB, NOCREATEROLE and NOREPLICATION by default; it may not
-- even name SUPERUSER, so the attributes are left at those defaults.
\set ON_ERROR_STOP on

SELECT format('CREATE ROLE %I LOGIN', r)
FROM unnest(ARRAY['chargeflow_session', 'chargeflow_billing', 'chargeflow_ocpi',
                  'chargeflow_anomaly', 'chargeflow_dashboard']) AS r
WHERE NOT EXISTS (SELECT FROM pg_roles WHERE rolname = r)
\gexec

ALTER ROLE chargeflow_session LOGIN PASSWORD :'pw_session';
ALTER ROLE chargeflow_billing LOGIN PASSWORD :'pw_billing';
ALTER ROLE chargeflow_ocpi LOGIN PASSWORD :'pw_ocpi';
ALTER ROLE chargeflow_anomaly LOGIN PASSWORD :'pw_anomaly';
ALTER ROLE chargeflow_dashboard LOGIN PASSWORD :'pw_dashboard';
-- The server enforces what readOnlyMode=always in the dashboard's JDBC URL only asks for.
ALTER ROLE chargeflow_dashboard SET default_transaction_read_only = on;

-- The administrator acts for the owner roles below (PostgreSQL 16: the creator holds ADMIN OPTION).
GRANT chargeflow_session, chargeflow_billing, chargeflow_ocpi, chargeflow_anomaly TO CURRENT_USER;

-- Each schema belongs to its service. Schemas and tables that an earlier deploy created as the
-- administrator (Flyway ran as it) move to the owner role, so the service can keep migrating them.
CREATE SCHEMA IF NOT EXISTS session AUTHORIZATION chargeflow_session;
CREATE SCHEMA IF NOT EXISTS billing AUTHORIZATION chargeflow_billing;
CREATE SCHEMA IF NOT EXISTS ocpi    AUTHORIZATION chargeflow_ocpi;
CREATE SCHEMA IF NOT EXISTS anomaly AUTHORIZATION chargeflow_anomaly;
ALTER SCHEMA session OWNER TO chargeflow_session;
ALTER SCHEMA billing OWNER TO chargeflow_billing;
ALTER SCHEMA ocpi    OWNER TO chargeflow_ocpi;
ALTER SCHEMA anomaly OWNER TO chargeflow_anomaly;

DO $$
DECLARE
    s record;
    r record;
BEGIN
    FOR s IN SELECT * FROM (VALUES ('session', 'chargeflow_session'), ('billing', 'chargeflow_billing'),
                                   ('ocpi', 'chargeflow_ocpi'), ('anomaly', 'chargeflow_anomaly')) AS v(nsp, owner)
    LOOP
        -- Tables, views and free-standing sequences; a sequence owned by a column follows its table.
        FOR r IN
            SELECT c.oid::regclass AS rel, c.relkind
            FROM pg_class c
            JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = s.nsp
              AND c.relkind IN ('r', 'p', 'v', 'm', 'S')
              AND pg_get_userbyid(c.relowner) <> s.owner
              AND NOT (c.relkind = 'S' AND EXISTS (
                  SELECT FROM pg_depend d
                  WHERE d.classid = 'pg_class'::regclass AND d.objid = c.oid AND d.deptype IN ('a', 'i')))
        LOOP
            EXECUTE format('ALTER %s %s OWNER TO %I',
                           CASE r.relkind WHEN 'S' THEN 'SEQUENCE' WHEN 'v' THEN 'VIEW'
                                          WHEN 'm' THEN 'MATERIALIZED VIEW' ELSE 'TABLE' END,
                           r.rel, s.owner);
        END LOOP;
    END LOOP;
END
$$;

-- Readers: the existing tables now, the tables later migrations create through default privileges.
GRANT USAGE ON SCHEMA session, billing, ocpi, anomaly TO chargeflow_dashboard;
GRANT SELECT ON ALL TABLES IN SCHEMA session, billing, ocpi, anomaly TO chargeflow_dashboard;
GRANT USAGE ON SCHEMA session, billing TO chargeflow_ocpi;
GRANT SELECT ON ALL TABLES IN SCHEMA session, billing TO chargeflow_ocpi;

ALTER DEFAULT PRIVILEGES FOR ROLE chargeflow_session IN SCHEMA session
    GRANT SELECT ON TABLES TO chargeflow_dashboard, chargeflow_ocpi;
ALTER DEFAULT PRIVILEGES FOR ROLE chargeflow_billing IN SCHEMA billing
    GRANT SELECT ON TABLES TO chargeflow_dashboard, chargeflow_ocpi;
ALTER DEFAULT PRIVILEGES FOR ROLE chargeflow_ocpi IN SCHEMA ocpi
    GRANT SELECT ON TABLES TO chargeflow_dashboard;
ALTER DEFAULT PRIVILEGES FOR ROLE chargeflow_anomaly IN SCHEMA anomaly
    GRANT SELECT ON TABLES TO chargeflow_dashboard;
