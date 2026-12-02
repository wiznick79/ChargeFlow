# In-cluster station simulator Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** An optional in-cluster station simulator (3 stations, CF-001..CF-003) so the Azure deployment shows live data without the owner's laptop.

**Architecture:** Station secrets are derived, not registered: `secret = base64url(HMAC-SHA256(seed, "station:" + id))` with a random Key Vault secret `simulator-seed`. session-service stores the hash of each derived secret at startup; the simulator derives the same passwords itself. The chart renders the simulator only when `simulator.enabled`, and lists/injects the seed only then. No operator token enters the cluster.

**Tech Stack:** Java 21, Spring Boot 3.5, JUnit 5/AssertJ/Testcontainers, Helm chart, PowerShell 7.4 scripts (`scripts/helm-azure-check.ps1`, `scripts/azure-smoke.ps1`).

**Spec:** `docs/superpowers/specs/2026-12-02-incluster-simulator-design.md` (also read ADR 0010, 0015, 0018 and `docs/azure.md`).

## Global Constraints

- No token, seed or station secret in the repo, an image, a log, an error message or Terraform state; the demo token stays read-only and untouched.
- The operator token (`api-token-sha256`) must not reach the simulator or any new code path.
- Local runs (kind, docker compose, `simulator.enabled: true` default in `values.yaml`) behave exactly as before: station auth off, no seed.
- Azure nodes are 2 x `Standard_B2s_v2`: simulator requests `cpu: 50m, memory: 256Mi`, limits `cpu: 500m, memory: 384Mi`, one replica.
- Commit messages end with `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`; plain separate git commands; do not push or merge.
- Never run Terraform or touch Azure; nothing on Azure may be claimed verified.
- `scripts/azure-demo-traffic.ps1` keeps working unchanged.

## Review Focus

- A seed that is set but shorter than 32 characters: session-service and the simulator must fail fast with a message that does not contain the seed (Tasks 1, 3).
- `count` outside 1..10 or a blank seed: blank seed means the feature is off (no rows written), not an error (Task 3).
- Restart idempotence: running the seeder twice leaves one row per station and the same hash; after a `PUT .../credential` rotation a restart restores the derived hash (Task 3).
- Neither a log line nor an exception contains the seed or a derived secret (Tasks 1, 3).
- Explicit `station-password` beats the seed; both blank means no `Authorization` header (Task 2).
- Simulator disabled: no simulator Deployment, no `simulator-seed` in the SecretProviderClass, no seed env in session-service (Task 5).
- Smoke test with the simulator on: the relaxed OCPI check still fails when the count did not rise at all (Task 6).

---

### Task 1: Secret derivation helper in `common`

**Files:**
- Create: `common/src/main/java/dev/chargeflow/common/StationSecrets.java`
- Test: `common/src/test/java/dev/chargeflow/common/StationSecretsTest.java`

**Interfaces:**
- Produces: `public final class StationSecrets` with `public static final int MIN_SEED_LENGTH = 32;`, `public static String derive(String seed, String stationId)` (base64url, no padding, 43 chars; throws `IllegalArgumentException` when the seed is null or shorter than 32 characters, or the station id is blank; the message never contains the seed) and `public static String sha256Hex(String secret)` (lower-case hex, same format as `StationCredentialService.sha256Hex`).

- [ ] **Step 1: Write the failing tests** in `StationSecretsTest`: `derivesTheKnownHmacVector` (compute the expected value for seed `"0123456789abcdef0123456789abcdef"` and id `"CF-001"` independently with `javax.crypto.Mac` in the test and compare), `differentStationsGetDifferentSecrets`, `differentSeedsGetDifferentSecrets`, `secretIsUrlSafeWithoutPaddingAnd43Chars`, `shortSeedIsRejectedWithoutEchoingIt` (31-char seed, message does not contain it), `nullOrBlankInputsAreRejected`, `sha256HexMatchesTheKnownVector` (`sha256Hex("abc")` equals `ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad`).
- [ ] **Step 2: Run** `mvn -pl common test -Dtest=StationSecretsTest` — Expected: compilation FAIL (class missing).
- [ ] **Step 3: Implement** `StationSecrets` with `javax.crypto.Mac("HmacSHA256")`, key = seed UTF-8 bytes, message = `"station:" + stationId` UTF-8.
- [ ] **Step 4: Run** the same command — Expected: PASS.
- [ ] **Step 5: Commit** `feat(common): derive station secrets from a seed`.

### Task 2: Simulator derives per-station passwords from a seed

**Files:**
- Modify: `station-simulator/src/main/java/dev/chargeflow/simulator/SimulatorProperties.java`, `SimulatorRunner.java`, `station-simulator/src/main/resources/application.yml`, README mention of `STATION_PASSWORD` if present (`grep -n STATION_PASSWORD README.md station-simulator`)
- Test: `station-simulator/src/test/java/dev/chargeflow/simulator/SimulatorPropertiesTest.java`, `SimulatorRunnerTest.java` (create if absent; look at how `SimulatedStationTest` builds stations)

**Interfaces:**
- Consumes: `StationSecrets.derive(String seed, String stationId)` (Task 1).
- Produces: new last record component `@DefaultValue("") String stationPasswordSeed` in `SimulatorProperties`, plus `public String passwordFor(String stationId)`: explicit `stationPassword` if non-blank, else `StationSecrets.derive(stationPasswordSeed, stationId)` if the seed is non-blank, else `""`. The compact constructor rejects a non-blank seed shorter than 32 characters (message names `stationPasswordSeed`, never the value). `application.yml` gets `station-password-seed: ${STATION_PASSWORD_SEED:}`.

- [ ] **Step 1: Write failing tests**: in `SimulatorPropertiesTest` update the `props(...)` helper for the new component and add `explicitPasswordWinsOverSeed`, `seedDerivesADifferentPasswordPerStation` (CF-001 vs CF-002, equal to `StationSecrets.derive(seed, id)`), `noPasswordAndNoSeedGivesBlank`, `shortSeedIsRejectedWithoutEchoingIt`. In `SimulatorRunnerTest`: `createStationUsesThePerStationPassword` — build a runner with seed set and `stations=2`, create stations 0 and 1, and assert each station's `OcppClient` authorization header decodes to `<id>:<derived secret>` (expose what is needed package-private; follow how `OcppClientAuthTest` inspects the header).
- [ ] **Step 2: Run** `mvn -pl station-simulator test` — Expected: FAIL.
- [ ] **Step 3: Implement** the property, `passwordFor`, the yml line, and change `SimulatorRunner.createStation` to pass `props.passwordFor(id)`. Fix every other caller of the record constructor (grep `new SimulatorProperties(`). The simulator's `pom.xml` already depends on `common`.
- [ ] **Step 4: Run** `mvn -pl station-simulator verify` — Expected: PASS.
- [ ] **Step 5: Commit** `feat(simulator): derive per-station passwords from a seed`.

### Task 3: session-service stores the derived demo-station credentials

**Files:**
- Create: `session-service/src/main/java/dev/chargeflow/session/auth/DemoStationSeeder.java`
- Modify: `session-service/src/main/java/dev/chargeflow/session/config/SessionConfig.java` (bean next to `stationCredentialSync`), `session-service/src/main/resources/application.yml` (`chargeflow.demo-stations.seed: ${DEMO_STATIONS_SEED:}` and `count: 3`)
- Test: `session-service/src/test/java/dev/chargeflow/session/auth/DemoStationSeederIT.java` (Testcontainers Postgres + Redis + Kafka exactly like `StationAdminIT`)

**Interfaces:**
- Consumes: `StationSecrets.derive`, `StationSecrets.sha256Hex` (Task 1); table `station_credential(station_id, secret_sha256, created_at)`.
- Produces: `public class DemoStationSeeder implements ApplicationRunner, Ordered` with constructor `(JdbcClient jdbc, String seed, int count)`; `getOrder()` returns `0` so it runs before `StationCredentialSync` (no order = last); `run` is a no-op when the seed is blank; otherwise it upserts the SHA-256 of `derive(seed, "CF-%03d")` for 1..count (same `ON CONFLICT` upsert as `StationCredentialService.issue`) and logs only the number of stations. Constructor throws `IllegalArgumentException` for a non-blank seed shorter than 32 characters (message without the seed) or `count` outside 1..10, so startup fails fast.

- [ ] **Step 1: Write failing tests** (`DemoStationSeederIT`, plus plain unit tests in the same file for constructor validation): `seedsOneRowPerStationWithTheDerivedHash` (property seed set, 3 rows CF-001..003 whose hash equals `sha256Hex(derive(seed, id))`, and the Redis hash `RedisKeys.STATION_SECRETS` has the same values after startup), `blankSeedWritesNothing`, `runningTwiceKeepsOneRowEach`, `restartRestoresARotatedCredential` (call `StationCredentialService.issue("CF-001")`, rerun the seeder, hash is the derived one again), `logsContainNeitherSeedNorSecret` (OutputCaptureExtension), `shortSeedFailsFast` and `countOutOfRangeFails` (unit).
- [ ] **Step 2: Run** `mvn -pl session-service verify -Dit.test=DemoStationSeederIT -Dtest=DemoStationSeederIT` — Expected: FAIL (class missing).
- [ ] **Step 3: Implement** `DemoStationSeeder` and its bean in `SessionConfig` reading `@Value("${chargeflow.demo-stations.seed:}")` and `@Value("${chargeflow.demo-stations.count:3}")`; the existing `StationCredentialSync` then publishes the rows to Redis.
- [ ] **Step 4: Run** `mvn -pl session-service verify` — Expected: PASS (existing `StationAdmin*IT` still green).
- [ ] **Step 5: Commit** `feat(session): seed derived credentials for the demo stations`.

### Task 4: Dev seed for the smoke station CF-004 / CARD-004

**Files:**
- Modify: `session-service/src/main/resources/db/dev/R__dev_seed_cards.sql` (add `('CARD-004','ACCEPTED')`), `ocpp-gateway/src/main/resources/application-dev.yml` (`seed-cards` gets `CARD-004`), `ocpi-service/src/main/resources/db/dev/R__dev_seed_locations.sql` (add `CF-004`, fictional Berlin address, same columns), and the comments naming CF-001..CF-003 in those files
- Test: existing tests that count or list seeded cards/locations (`grep -rn "CARD-003\|CF-003" --include=*Test.java --include=*IT.java`); add one assertion in the ocpi or session IT that already reads the seed, e.g. `CF-004` has a location row

- [ ] **Step 1: Write the failing assertion**: in the ocpi IT that checks seeded locations, assert `CF-004` exists (find with `grep -rn "station_location" ocpi-service/src/test`). If none checks the seed, add `DevSeedLocationsIT` assertions to the closest existing IT instead of a new container setup.
- [ ] **Step 2: Run** `mvn -pl ocpi-service verify` — Expected: FAIL on CF-004.
- [ ] **Step 3: Make the seed edits** listed above. The simulator's default id-tags and station count stay CF-001..CF-003 / CARD-001..CARD-003.
- [ ] **Step 4: Run** `mvn -pl session-service,ocpp-gateway,ocpi-service verify` — Expected: PASS (fix any test that hard-codes the card or location count).
- [ ] **Step 5: Commit** `feat(dev): seed CARD-004 and CF-004 for the smoke test`.

### Task 5: Chart wiring, Azure values and render checks

**Files:**
- Modify: `scripts/helm-azure-check.ps1` (first, test-first), `deploy/helm/chargeflow/templates/secretproviderclass.yaml`, `deploy/helm/chargeflow/templates/_service.tpl`, `deploy/helm/chargeflow/values-azure.yaml`, `deploy/helm/chargeflow/values.yaml` (comment only on `simulator.enabled`)

**Interfaces:**
- Consumes: env names `STATION_PASSWORD_SEED` (Task 2) and `DEMO_STATIONS_SEED` (Task 3); synced Secret `chargeflow-backends` key `simulator-seed`.
- Produces: in `_service.tpl`, a service flag `demoStationSeed: true` that renders `DEMO_STATIONS_SEED` (from `chargeflow-backends`/`simulator-seed`) only when `simulator.enabled` is true; in `secretproviderclass.yaml`, the object `simulator-seed` appended to `secrets.keyVault.objects` (both the `secretObjects.data` and `parameters.objects` loops) only when `simulator.enabled`.

- [ ] **Step 1: Extend `helm-azure-check.ps1`** (it must fail before the chart changes): `$azureModules` now includes `station-simulator`; Azure render with the simulator on asserts Deployments are all seven; the `station-simulator` Deployment has `GATEWAY_URL=ws://ocpp-gateway:8080/ocpp`, env `STATION_PASSWORD_SEED` from `chargeflow-backends`/`simulator-seed`, requests `50m`/`256Mi` and limits `500m`/`384Mi`, replicas 1, and no env whose name starts with `AUTH_` or whose secret key is `api-token-sha256`, `demo-token-sha256`, `ocpi-token-sha256`; session-service has `DEMO_STATIONS_SEED` from the same key and no other Deployment does; pace env on the simulator is `CHARGEFLOW_SIMULATOR_IDLEBETWEENSESSIONS=120s`; the SecretProviderClass syncs seven keys (the existing six plus `simulator-seed`) and its objects list contains `objectName: simulator-seed`. Add a second Azure render with `--set simulator.enabled=false` asserting: six Deployments, no `station-simulator`, no `DEMO_STATIONS_SEED` in session-service, six keys and no `simulator-seed`. Update the header comment and the old "no station-simulator" line. Keep the default-values section as is.
- [ ] **Step 2: Run** `pwsh scripts/helm-azure-check.ps1` — Expected: FAIL on the new checks.
- [ ] **Step 3: Implement the chart changes.** `values-azure.yaml`: `simulator.enabled: true` (comment: needs Key Vault secret `simulator-seed`, runbook step 4); under `services.station-simulator`: `env` with `GATEWAY_URL: ws://ocpp-gateway:8080/ocpp`, `CHARGEFLOW_SIMULATOR_IDLEBETWEENSESSIONS: 120s`, `CHARGEFLOW_SIMULATOR_FAILURE_DISCONNECTPROBABILITY: "0.005"`, `..._FAULTPROBABILITY: "0.005"`, `..._DUPLICATEPROBABILITY: "0.02"`, a `secretEnv` entry `{name: STATION_PASSWORD_SEED, secretName: chargeflow-backends, key: simulator-seed}` (YAML anchor like the others), resources as in Global Constraints; `session-service.demoStationSeed: true`. Comment the pace arithmetic (about 2.3 min cycle, roughly 1,900 CDRs a day for 3 stations).
- [ ] **Step 4: Run** `pwsh scripts/helm-azure-check.ps1` — Expected: `all chart render checks passed`.
- [ ] **Step 5: Commit** `feat(helm): optional in-cluster simulator on Azure`.

### Task 6: Smoke test coexists with the live simulator

**Files:**
- Modify: `scripts/azure-smoke.ps1` (header text, params, helper, self-test, check 13)

**Interfaces:**
- Produces: `function Test-RoseAtLeastOne($Before, $After)` (true when both non-null and `[long]$After -ge [long]$Before + 1`); switch `-SimulatorRunning`; default `-IdTag` changes to `CARD-004`; header and examples use `-StationId CF-004`.

- [ ] **Step 1: Write failing self-test assertions** in the script's `-SelfTest` block next to `Test-RoseByOne`: `Test-RoseAtLeastOne 5 5` is false, `5 6` true, `5 9` true, `$null 6` false, `5 $null` false; and the `-DryRun` plan text for check 13 mentions "at least one" when `-SimulatorRunning` is set (assert on the helper that builds that line).
- [ ] **Step 2: Run** `pwsh scripts/azure-smoke.ps1 -SelfTest` — Expected: FAIL.
- [ ] **Step 3: Implement**: add the helper, the switch and the default; in check 13 use `Test-RoseAtLeastOne` and a PASS detail "(simulator running: other CDRs may be included)" when `-SimulatorRunning`; check 12 (per station) stays exact. Update the header: CF-004/CARD-004 is the smoke station, and the simulator owns CF-001..CF-003.
- [ ] **Step 4: Run** `pwsh scripts/azure-smoke.ps1 -SelfTest` and `pwsh scripts/azure-smoke.ps1 -Host h.example.com -StationId CF-004 -SimulatorRunning -DryRun` — Expected: self-test passes; dry run prints the relaxed check 13.
- [ ] **Step 5: Commit** `feat(scripts): smoke test runs on CF-004 beside the in-cluster simulator`.

### Task 7: Documentation, ADR 0019, final verification

**Files:**
- Create: `docs/adr/0019-in-cluster-simulator.md`
- Modify: `docs/azure.md` (runbook: step 4 gets `simulator-seed` creation, random 48 bytes via `[Convert]::ToBase64String` of `RandomNumberGenerator`, set in Key Vault without printing it, required before the first sync because the chart lists it; step 8 and the smoke step use CF-004/CARD-004 and `-SimulatorRunning`; step 11 says the laptop script rotates CF-001..N secrets and so must only run with the simulator off (`--set simulator.enabled=false` / values change, restart session-service to restore the derived hashes); diagnostics rows: simulator pod `ContainerCreating`/`FailedMount` = `simulator-seed` missing; stations offline with 401 on the handshake = seed differs between simulator and session-service or session-service not restarted after a rotation; Postgres growth), `docs/adr/0018-azure-dashboard-access.md` (decision 6 pointer to ADR 0019), `README.md` (one pointer line), the spec status line (Approved)
- Test: none new; run the full verification below

**Interfaces:** none.

- [ ] **Step 1: Write ADR 0019** (context, decision with the derivation, rejected B and C, consequences including the seed as a root secret for demo stations only, pace and growth numbers, smoke coexistence, and an honest "Not verified on Azure" list: Key Vault sync of `simulator-seed`, the simulator reaching the gateway in the real cluster, memory fit on the nodes, overnight growth, the pace figures).
- [ ] **Step 2: Update the docs** listed above; add under Results in `docs/azure.md` nothing (no real run happened).
- [ ] **Step 3: Verify**: `mvn -pl common,station-simulator,session-service,ocpp-gateway,ocpi-service verify` — Expected: BUILD SUCCESS; `pwsh scripts/helm-azure-check.ps1` — all checks pass; `pwsh scripts/azure-smoke.ps1 -SelfTest` and `pwsh scripts/azure-demo-traffic.ps1 -SelfTest` — pass; `git grep -n "simulator-seed"` shows no value, only names.
- [ ] **Step 4: Commit** `docs(azure): ADR 0019 and runbook for the in-cluster simulator`.
