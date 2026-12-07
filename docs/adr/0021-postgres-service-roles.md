# ADR 0021: One Postgres role per service, and verified TLS on Azure

- Status: Accepted
- Date: 2026-12-07

## Context

A security review found that every database service on Azure logs in to Postgres as the Flexible Server
administrator `chargeflow` ([ADR 0015](0015-azure-target.md)). That login owns all four schemas and can
create roles, schemas and databases. A bug or an SQL injection in any one service could therefore read,
change or drop every other service's data. The dashboard's `readOnlyMode=always` and Hikari `read-only`
([ADR 0005](0005-read-api-and-dashboard.md)) only ask the driver for read-only transactions; the server
enforces nothing. ocpi-service reads `billing` and `session` only by convention ([ADR 0012](0012-ocpi-slice.md)).

The same review found that the JDBC URLs use `sslmode=require`: the connection is encrypted, but the
server's certificate is not checked, so anything able to answer on the Postgres address inside the VNet
would get the password.

Who touches which schema:

| Service | Owns (Flyway migrations, reads, writes) | Reads |
|---|---|---|
| session-service | `session` | |
| billing-service | `billing` | |
| ocpi-service | `ocpi` | `session`, `billing` |
| anomaly-service | `anomaly` | |
| api-dashboard | | `session`, `billing`, `ocpi`, `anomaly` |

The server is private (VNet integration, no public endpoint), so Terraform, which runs on the
operator's machine, cannot connect to it to create roles.

## Decision

1. **Five login roles**, `chargeflow_<role>` for `session`, `billing`, `ocpi`, `anomaly` and `dashboard`
   (the chart's `services.<name>.dbRole`):
   - each of the first four owns its own schema and everything in it, so its Flyway can keep migrating;
   - `chargeflow_ocpi` and `chargeflow_dashboard` get `USAGE` and `SELECT` on the schemas they read.
     Default privileges (`ALTER DEFAULT PRIVILEGES FOR ROLE <owner>`) extend that to tables later
     migrations create;
   - `chargeflow_dashboard` also gets `default_transaction_read_only = on`. Its privileges are
     `SELECT` only either way, so the server refuses its writes, not only the driver;
   - no role can create roles, databases or schemas, or reach a schema it is not listed for.
     The roles are created by a non-superuser with the PostgreSQL defaults (`NOSUPERUSER`, `NOCREATEDB`,
     `NOCREATEROLE`, `NOREPLICATION`).
2. **Terraform generates the passwords** (`random_password`, as for the administrator) and writes them to
   Key Vault as `db-password-<role>` (`modules/postgres`, variable `service_roles`). The administrator's
   password stays `db-password`.
3. **An in-cluster Job creates the roles.** `db-roles` (`templates/db-roles.yaml`) runs
   `files/db-roles.sql` with psql as the administrator:
   - it is an Argo CD `Sync` hook in wave -1, recreated on every sync (`BeforeHookCreation`). The
     ServiceAccount, the SecretProviderClass and the SQL ConfigMap come first (wave -2), and the services
     come after (wave 0);
   - the script is idempotent: it creates missing roles, sets every password, and moves the schemas and
     any tables an earlier deploy created as the administrator to their owner role. It also re-grants the
     readers. A deploy that predates this ADR is therefore migrated by its next sync;
   - it reads all six passwords as files from the Key Vault CSI mount (since ADR 0022, its own mount of
     the db-admin vault). psql reads the five role passwords itself (`\set` with a backquoted `cat`), so
     none is ever in an argument list;
   - the image is `postgres:16-alpine`, pinned by digest. The pod runs non-root, with a read-only root file
     system and no capabilities.
   Considered and rejected:
   - creating the roles from Terraform: the server is unreachable from outside the VNet;
   - an init container in each service: that puts the administrator's password into every pod's spec;
   - Flyway placeholders: the roles must exist before the services can log in.
4. **The chart switch `db.serviceRoles.enabled`.** Off in `values.yaml`; on in `values-azure.yaml`, where it
   needs the Key Vault mount. With it on, each database service gets `DB_USER=chargeflow_<dbRole>` and
   `DB_PASSWORD` from the key `db-password-<dbRole>`, and no Deployment references `db-password`. On kind
   and in Docker Compose every service still logs in as `chargeflow`: a local database with a published
   development password gains nothing from the split.
5. **Verified TLS.** The Azure JDBC URLs use `sslmode=verify-full` with
   `sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory`:
   - pgjdbc checks the certificate chain against the JRE's `cacerts` and the host name against the server
     name;
   - Azure's certificates chain to DigiCert Global Root G2 or Microsoft RSA Root Certificate Authority
     2017. Both are in the Temurin 21 `cacerts` of the service image and in the Alpine CA bundle of the
     psql image (checked when this ADR was written);
   - the Job uses `PGSSLMODE=verify-full` and `PGSSLROOTCERT=system`.
6. **Checks.**
   - `scripts/helm-azure-check.ps1` asserts, among other things:
     - the per-service `DB_USER` and secret keys;
     - that no Deployment references `db-password`;
     - the Job's hook, wave, pinned image, TLS settings, mount and security context;
     - the waves of the ServiceAccount and SecretProviderClass;
     - `verify-full` in every Azure `DB_URL`;
     - that a `dbRole` the SQL does not know fails the render.
   - The SQL was tested against PostgreSQL 16 with a non-superuser administrator holding `CREATEROLE`,
     as on Azure. Both starting points were covered:
     - a database left by an earlier deploy: ownership moved, including identity and serial sequences;
     - a fresh database: every service's real Flyway migrations applied as its own role.
     The checks cover cross-schema reads and writes, `CREATE SCHEMA` and `CREATE ROLE`, the dashboard's
     writes and the idempotent re-run.

## Consequences

- A compromised or buggy service reaches only its own schema through its database login.
  ocpi-service and the dashboard can read, but not change, what they read today.
- **Not closed by this ADR, closed by [ADR 0022](0022-db-admin-identity.md):** as written here, every
  ChargeFlow pod shared one workload identity and one SecretProviderClass, so code inside any pod could read
  every Key Vault secret, including `db-password`, from the CSI mount or with the identity's token. ADR 0022
  gives the Job its own identity, ServiceAccount and SecretProviderClass. It also moves `db-password` (with a
  copy of the role passwords) to a separate vault that only that identity reads, and drops it from the
  services' class and synced Secret. Per-service identities remain a follow-up: a service can still read the
  other services' `db-password-<role>` (ADR 0022 says why that was left).
- The administrator's password is used only by the Job, and by the operator's `psql` debug pod
  ([docs/azure.md](../azure.md)), which runs as the Job's ServiceAccount since ADR 0022.
- **Rotating a role password:** taint or replace its `random_password` in Terraform, apply, then sync
  `chargeflow` in Argo CD. The Job sets the new password, and the new pods read it. The Job runs only on a
  sync, so a changed Key Vault value without a sync leaves the old password in Postgres.
- A failed Job (Postgres unreachable, a certificate or a password problem) fails the Argo CD sync before
  any service is replaced, and the running pods keep their old login. `kubectl -n chargeflow logs job/db-roles`
  shows the psql error.
- One more Postgres connection during a sync (31 of the 35 user connections of B_Standard_B1ms, ADR 0015).
- The psql image is a Docker Hub image pinned by digest. Dependabot does not track Helm values, so it is
  bumped by hand, along with the server's major version.
- **Not run against Azure yet:** the Job, the ownership move on the existing database and `verify-full`
  are checked locally and by render assertions only. The next apply must check them (runbook,
  [docs/azure.md](../azure.md)).
