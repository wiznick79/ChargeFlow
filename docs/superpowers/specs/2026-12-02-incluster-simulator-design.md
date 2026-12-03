# In-cluster station simulator for the Azure demo: design

Date: 2026-12-02. Status: Approved. Follow-up to ADR 0018 decision 6 (which listed the
in-cluster simulator as out of scope). The decision record will be ADR 0019.

## Intent

The owner wants to show the Azure deployment (interview, demo) without a laptop running
`scripts/azure-demo-traffic.ps1`. An optional in-cluster simulator keeps stations online and produces
sessions and CDRs on its own.

## Goals

- `simulator.enabled: true` in `values-azure.yaml` gives 3 live stations (CF-001..CF-003) with no manual step
  beyond one extra Key Vault secret at deploy time.
- The operator token never enters the cluster; no secret in the repo, an image, a log or Terraform state.
- Safe to leave running for days: bounded growth in Postgres and Event Hubs.
- The laptop script and the smoke test keep working.

## Non-goals / anti-goals

- No operator token, no `/admin` call from inside the cluster. The demo token stays read-only and untouched.
- No fixed station secret in the repo (public endpoint: anyone could impersonate stations).
- Not verified on Azure from this session (no Terraform, no Azure access): the owner records a real run.

## Approaches (chosen: A)

- **A. Derived secrets (chosen).** Station secret = `base64url(HMAC-SHA256(seed, "station:" + stationId))`,
  with `seed` a random Key Vault secret `simulator-seed`. session-service writes the SHA-256 of each derived
  secret for CF-001..CF-00N into `station_credential` at startup (before the Redis sync); the simulator derives
  the same passwords itself. Trade-off: small Java changes in common, session-service and station-simulator;
  the seed is a root secret for the demo stations only (present only when the simulator is enabled).
- **B. Hook Job with the operator token.** No Java, but the plain operator token (admin on session-service)
  would live in the vault and the cluster, and the Job would need RBAC to hand each rotated secret to the
  simulator pod. Rejected.
- **C. Fixed demo secrets in the repo.** Rejected (anti-goal).

## Design

1. **Derivation** (`common`): `StationSecrets.derive(seed, stationId)`; the seed must be at least 32
   characters. One unit-tested helper used by both sides so they cannot drift.
2. **session-service**: `DemoStationSeeder` (ApplicationRunner, ordered before `StationCredentialSync`),
   active only when `chargeflow.demo-stations.seed` is set (env `DEMO_STATIONS_SEED`, count default 3, the
   id format `CF-%03d`). Upserts the hash per station in Postgres, the same table and rule as `issue()`;
   idempotent; never logs the seed or a secret. Property blank: the bean exists but does nothing, behaviour unchanged.
3. **station-simulator**: new `chargeflow.simulator.station-password-seed` (env `STATION_PASSWORD_SEED`).
   When set, each station's password is derived from it; an explicit `station-password` still wins.
   `SimulatorRunner.createStation` passes the per-station password, so one pod runs all stations.
4. **Chart**: `simulator.enabled` stays in the same chart. `values-azure.yaml` turns it on and gives the
   station-simulator service `GATEWAY_URL=ws://ocpp-gateway:8080/ocpp` (in-cluster, works with a staging
   certificate), `STATION_PASSWORD_SEED` from the synced Secret key `simulator-seed`, and the same seed as
   `DEMO_STATIONS_SEED` on session-service. `simulator-seed` is added to `secrets.keyVault.objects` only when
   the simulator is enabled (a listed but missing secret leaves every pod in `FailedMount`). The pod
   keeps the chart's hardening (non-root, read-only root, no extra ServiceAccount permissions).
   Resources: requests 50m CPU / 256Mi, limits 500m / 384Mi (one pod). The startup probe window already
   covers a gateway that is not ready yet; the simulator reconnects on its own.
5. **Pace** (`values-azure.yaml` env on the simulator, not the dev profile, so the local demo is unchanged):
   `idle-between-sessions` about 2 min, failure injection low, so about one session per station every 2-3
   minutes (roughly 2,000 CDRs a day). `processed_event` and published outbox rows are already pruned
   (ADR 0017); CDRs and sessions are not, so the pace is the bound. Exact values are settled in the plan,
   checked by a test that renders the chart.
6. **Smoke test**: `scripts/azure-smoke.ps1` defaults to station `CF-004` and card `CARD-004`, which the
   simulator does not use (this also avoids the `PUT .../credential` rotation breaking a simulator station
   and an overlapping-card anomaly). Needs dev seed rows: card `CARD-004` (gateway) and `CF-004` location
   (ocpi). Check 13 (global OCPI `X-Total-Count`) becomes "rose by at least one" with a note when the
   simulator is on (new `-SimulatorRunning` switch), otherwise unchanged. Check 12 (per station) is unchanged.
7. **Checks and docs**: `scripts/helm-azure-check.ps1` asserts the new wiring (simulator Deployment present
   with the seed env from the Secret, no operator token anywhere in it, `simulator-seed` listed, the
   simulator off when the flag is off). Runbook step for creating `simulator-seed` (random 48 bytes, never
   printed), `docs/azure.md` diagnostics rows, ADR 0019, ADR 0018 pointer, README pointer. The laptop script
   stays; it rotates CF-001..N secrets, so the runbook says to run it only with the in-cluster simulator off.

## Open for the builder

Exact pace numbers; whether `CF-004` uses the existing dev seed files or a new migration; wording of docs.

## Not verifiable here

Everything on Azure: Key Vault sync of the new secret, the simulator reaching the gateway in the real
cluster, memory fit on the two nodes, overnight growth. The docs will say so.
