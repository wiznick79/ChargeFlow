# ADR 0019: An optional in-cluster station simulator on Azure

- Status: Accepted
- Date: 2026-12-02

## Context

[ADR 0018](0018-azure-dashboard-access.md), decision 6, kept the simulated stations on the owner's
machine (`scripts/azure-demo-traffic.ps1`) and listed an in-cluster simulator as out of scope: a station
secret only exists after an `/admin` call with the operator token, so an in-cluster simulator would need a
bootstrap Job plus a vault write. The owner now wants to show the Azure deployment (interview, demo)
without a laptop running that script: the stations should be online and produce sessions and CDRs on their
own. Constraints: the operator token must not enter the cluster; no secret in the repository, an image, a
log or Terraform state (the gateway is public, so a fixed station secret in the repo would let anyone
impersonate the stations); safe to leave running for days; the laptop script and the smoke test keep
working. The full design is `docs/superpowers/specs/2026-12-02-incluster-simulator-design.md`.

## Decision

1. **Station secrets are derived from a seed.** `StationSecrets.derive(seed, stationId)` in `common` is
   `base64url(HMAC-SHA256(seed, "station:" + stationId))` (43 characters, unpadded). The seed must be at
   least 32 characters. Both sides call this one helper, so they cannot drift.
2. **session-service stores the matching hashes.** `DemoStationSeeder` (an `ApplicationRunner` ordered
   before `StationCredentialSync`) is active only when `chargeflow.demo-stations.seed` is set (env
   `DEMO_STATIONS_SEED`; `chargeflow.demo-stations.count`, default 3, at most 10). At every startup it
   upserts `SHA-256(derive(seed, "CF-00N"))` into `station_credential` for `CF-001`..`CF-00N`, then the
   normal sync publishes the table to Redis. It never logs the seed or a secret. The bean always exists;
   with a blank seed it is a no-op and nothing changes.
3. **The simulator derives its own passwords.** `chargeflow.simulator.station-password-seed` (env
   `STATION_PASSWORD_SEED`): when set, each station's password is derived from it; an explicit
   `station-password` still wins. One pod runs all three stations (`CF-001`..`CF-003`).
4. **Helm chart.** `simulator.enabled` (default true in `values.yaml`; the Azure values also turn it on)
   renders the station-simulator Deployment. On Azure, with it on:
   - the Key Vault secret `simulator-seed` is listed in `secrets.keyVault.objects` and synced into
     Secret `chargeflow-backends` (seven keys instead of six); it feeds `STATION_PASSWORD_SEED` of the
     simulator and `DEMO_STATIONS_SEED` of session-service, and nothing else. It is a file in the CSI mount
     of the other six pods and a key of the synced Secret; the simulator pod has `keyVaultMount: false` (no
     CSI mount, no workload identity, default ServiceAccount without a token, no vault access) and reads
     only the one environment variable through a `secretKeyRef`. With
     `simulator.enabled=false` the object, the simulator Deployment and `DEMO_STATIONS_SEED` are not
     rendered (six keys), because a listed but missing vault secret leaves every pod in `FailedMount`;
   - the simulator connects in-cluster: `GATEWAY_URL=ws://ocpp-gateway:8080/ocpp` (no TLS hop, so a staging
     certificate does not matter);
   - pace: `CHARGEFLOW_SIMULATOR_IDLEBETWEENSESSIONS=120s`, disconnect and fault probabilities `0.005`,
     duplicate probability `0.02`. Set in `values-azure.yaml`, so the local dev profile is unchanged;
   - one pod, requests 50m CPU / 256Mi, limits 500m CPU / 384Mi, with the chart's usual hardening
     (non-root, read-only root file system, no extra permissions). `scripts/helm-azure-check.ps1` asserts
     all of the above, including the three failure probabilities, the missing CSI mount, workload identity
     and token, and that no `AUTH_*` or token key reaches the simulator;
   - the station count (3, the simulator default) must equal `chargeflow.demo-stations.count` of
     session-service (3, in its `application.yml`) and stay below the smoke station `CF-004`; the check
     asserts that the simulator's stations stay within `CF-001`..`CF-003`;
5. **The smoke test moves to its own station and card.** `scripts/azure-smoke.ps1` defaults to `CF-004`
   and `CARD-004` (dev seed rows for the gateway card and the OCPI location), which the simulator does not
   use: that avoids the `PUT .../credential` rotation breaking a simulator station and an overlapping-card
   anomaly. The new switch `-SimulatorRunning` relaxes check 13 (global OCPI `X-Total-Count` rose by at
   least one instead of exactly one); check 12 (per station) stays exact.
6. **The laptop script stays** as the alternative (more stations, a fast scenario, no cluster change), with
   one rule: it rotates the secrets of `CF-001`..`CF-00N`, so run it only while the in-cluster simulator is
   off (`simulator.enabled=false`), and afterwards restart session-service (which rewrites the derived
   hashes) or re-enable the simulator.

## Rejected

- **B. A hook Job with the operator token.** No Java change, but the plain operator token (admin on
  session-service) would live in the vault and the cluster, and the Job would need RBAC to hand each
  rotated secret to the simulator pod.
- **C. Fixed demo secrets in the repository.** The endpoint is public; anyone could impersonate the
  stations.

## Consequences

- **The seed is a root secret for the demo stations only.** Whoever has it can derive the secret of any
  `CF-00N` and connect as that station. It is used (as an environment variable) only by the simulator and session-service, only when the
  simulator is enabled; it is created by the operator (random 48 bytes, sent to Key Vault by an in-process
  REST call so it is on no command line and in no file, runbook step 4) and never passes through
  Terraform, the repository, an image or a log. It cannot authenticate anything else
  (no `/admin`, no `/api`). The operator token never enters the cluster. Rotating the seed means a new vault
  value, waiting until the synced Secret has changed, and then a restart of session-service and the simulator.
- **The operator must create `simulator-seed` before the chart syncs** when the simulator is enabled, for
  the same reason as the token hashes in ADR 0018: a listed secret that does not exist leaves every pod in
  `ContainerCreating` (`FailedMount`).
- **Station credentials of CF-001..CF-00N are owned by the seed.** session-service overwrites them at
  every startup, so a secret issued by `PUT /admin/stations/CF-001/credential` is replaced by the derived
  one at the next restart (and a PUT while the simulator runs breaks that simulator station until the next
  restart).
- **Growth.** The design target is one session per station about every 2.3 minutes (the 120 s idle plus the
  session itself), so about 1,900 CDRs a day for three stations. `processed_event` and published outbox
  rows are pruned ([ADR 0017](0017-transaction-counter-and-retention.md)); sessions and CDRs are not, so the
  pace is the bound. About two weeks of running means tens of thousands of CDR rows: small for Postgres
  32 GiB, but it grows until the deployment is torn down.
- **Smoke coexistence:** run the smoke on `CF-004` with `-SimulatorRunning`. The smoke adds one real
  session and CDR for `CARD-004`.
- Memory: the simulator adds one pod to two small nodes; the 256Mi request and 384Mi limit are chosen, not
  measured.

## Verified and not verified on Azure

The work was built and tested without Azure access first (unit and integration tests, `helm template`
assertions, script self-tests). It then ran on Azure on 2026-12-04; the run is recorded in
[azure.md](../azure.md) (Results of the third real apply). **Verified:** the Key Vault sync of
`simulator-seed` into `chargeflow-backends` through the CSI driver (seven keys); the simulator reaching the
gateway in the cluster (`ws://ocpp-gateway:8080/ocpp`) and the three stations authenticating with the derived
secrets against the hashes session-service wrote; the memory fit (about 143Mi in use against the 256Mi
request and 384Mi limit); the pace, measured as 25 finished sessions in about 17 minutes (one per station
every 2.1 minutes, about 2,000 CDRs a day against the 1,900 estimated); the smoke test passing on `CF-004`
beside the running simulator.

**Not verified:**

- growth overnight and over days (Postgres size, Event Hubs): no run lasted more than about 40 minutes;
- behaviour after a node or gateway restart beyond the first start;
- the volume of the simulator's DEBUG frame logging for an unattended deployment (about 19 MB a day).
