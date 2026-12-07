# ChargeFlow

[![CI](https://github.com/wiznick79/ChargeFlow/actions/workflows/ci.yml/badge.svg)](https://github.com/wiznick79/ChargeFlow/actions/workflows/ci.yml)
[![Images and cluster](https://github.com/wiznick79/ChargeFlow/actions/workflows/images.yml/badge.svg)](https://github.com/wiznick79/ChargeFlow/actions/workflows/images.yml)

An event-driven backend for an EV charging network. Simulated stations speak a subset of the public
**OCPP 1.6J** protocol; the backend turns messages into charging sessions and priced charge detail
records (CDRs), keeps live station state in Redis, and exposes a REST API and a small dashboard.

Built with Java 21, Spring Boot 4.2 (Spring Framework 7.1, Jackson 3), Kafka (KRaft), PostgreSQL 16, Redis and Testcontainers.

**Want the picture first?** Open [docs/architecture-map.html](docs/architecture-map.html) in a browser:
an interactive system map, a walk through one charging session, the topics and tables, what happens
when a component is down, and how to run it. It is one self-contained file (no server needed).

![The ChargeFlow dashboard with four simulated stations, live connector status, sessions and revenue](docs/img/dashboard.jpg)

> **Status:** Phases 1, 2 and 3 are complete; Phase 3 has been applied to Azure four times (see [docs/azure.md](docs/azure.md)).
> Stations connect and charge; the session service turns events into sessions and live station state;
> billing prices each completed session into a charge detail record; the API and a small dashboard
> show it all live. Phase 2 adds hardened container images, Helm charts on kind, Prometheus, Grafana
> and Tempo with an event-latency SLO, CI image builds and scans, and a k6 load test: the SLO held at
> 100 stations and failed at 300 stations with 3 listener threads in 2 of 4 runs on one desktop; with 6
> threads it passed at 300 and failed at 600 ([numbers](docs/performance.md)). The transaction-id counter is
> seeded from Postgres, and dedupe and outbox rows are pruned ([ADR 0017](docs/adr/0017-transaction-counter-and-retention.md)).
> Phase 3 adds token and station authentication, driver and fleet cards with monthly spend limits, an
> OCPI 2.2.1 interface for roaming partners, transaction anomaly rules, and an Azure deployment
> (Terraform, Argo CD, image promotion). It was applied for real four times (2026-12-02 to 2026-12-05):
> the smoke test passed, and the dashboard, the in-cluster simulator and the deploy wrapper were each
> exercised there. Results and what is still unverified are recorded in [docs/azure.md](docs/azure.md).

**Where to read more:** [Architecture and design trade-offs](docs/architecture.md) ·
[Architecture decision records](docs/adr) · [Performance](docs/performance.md) · [REST API](#rest-api) ·
[Azure runbook](docs/azure.md)

```mermaid
flowchart LR
    SIM["station-simulator"] -- "OCPP 1.6J / WebSocket" --> GW["ocpp-gateway"]
    GW -- "Kafka" --> SES["session-service"]
    SES -- "Kafka" --> BIL["billing-service"]
    SES -- "Kafka" --> ANO["anomaly-service"]
    BIL -- "Kafka (CDRs, spend)" --> SES
    SES --- PGS[("Postgres")]
    SES --- R[("Redis")]
    BIL --- PGB[("Postgres")]
    ANO --- PGA[("Postgres")]
    API["api-dashboard<br/>REST + UI"] --- R
    API --- PGS
    API --- PGB
    API --- PGA
    OCPI["ocpi-service<br/>OCPI 2.2.1"] --- R
    OCPI --- PGB
```

## Try it in two minutes

With JDK 21, Maven and Docker installed, from a PowerShell prompt in the repository root:

```powershell
./scripts/demo.ps1
```

This starts Kafka, Postgres and Redis, builds the project, starts the gateway, session, billing,
anomaly, OCPI and API services and a simulator with four stations, and opens the dashboard at
http://localhost:8084. Within a minute you will see stations connect, sessions start and finish,
and priced CDRs and revenue accumulate. The simulator has four stations but the dev profile seeds
three cards, so one card is used at two stations and the anomaly rule `OVERLAPPING_CARD_USE` reports
it (`/api/anomalies`); `-Stations 3` avoids that. The simulator is seeded, so runs are reproducible, and it
injects a few disconnects, faults and duplicate messages to exercise the failure handling. The API
docs are at http://localhost:8084/swagger-ui.html.

```powershell
./scripts/stop-demo.ps1            # stop the services
./scripts/stop-demo.ps1 -Infra -Volumes   # also stop Docker and delete the data
```

The manual steps behind the script are in [Quick start](#quick-start).

## Modules

| Module | Role | Default port |
|---|---|---|
| `common` | Event records, topic names, JSON config, OCPP frame/payload model (library) | – |
| `station-simulator` | Fake OCPP stations | 8081 |
| `ocpp-gateway` | WebSocket server, publishes to Kafka | 8080 |
| `session-service` | Builds sessions, Postgres + Redis | 8082 |
| `billing-service` | Prices sessions into CDRs | 8083 |
| `api-dashboard` | REST API + dashboard | 8084 |
| `ocpi-service` | OCPI 2.2.1 CPO interface: Locations and CDRs for roaming partners | 8085 |
| `anomaly-service` | Transaction anomaly rules over completed sessions, Postgres | 8086 |
| `e2e` | End-to-end test: the real jars plus the simulator against Testcontainers | – |

Java package root is `dev.chargeflow.<module>` using the short module name (`simulator`, `gateway`,
`session`, `billing`, `api`, `ocpi`, `anomaly`, `common`).

## Prerequisites

- JDK 21
- Maven 3.9+
- Docker with Compose v2 (Docker Desktop on Windows/macOS)

## Quick start

1. Start the infrastructure (Kafka in KRaft mode, Postgres, Redis, and a one-shot job that creates the topics):

   ```powershell
   docker compose up -d
   ```

   Optional Kafka UI at http://localhost:8090:

   ```powershell
   docker compose --profile ui up -d
   ```

   Alternatively run the whole stack in containers (builds the seven service images from
   `docker/service.Dockerfile` the first time; this replaces steps 2 and 3, and the dashboard is then
   at http://localhost:8084):

   ```powershell
   docker compose --profile apps up -d --build
   ```

   `scripts/image-smoke.ps1 -Module <name> -WithInfra` builds and health-checks a single image.

2. Build and test everything (integration tests start their own containers, so Docker must be running):

   ```powershell
   mvn verify
   ```

3. Start the gateway, the session service, billing, the API and the simulator (five terminals). The
   `dev` profile seeds the demo cards (`CARD-001`..`CARD-003`, plus `CARD-004` for the smoke test; `CARD-BAD` is blocked) and a tariff,
   and makes the simulator fast, reproducible (fixed seed) and slightly unreliable (random
   disconnects, faults and duplicates):

   ```powershell
   mvn -pl ocpp-gateway spring-boot:run "-Dspring-boot.run.profiles=dev"
   ```

   ```powershell
   mvn -pl session-service spring-boot:run "-Dspring-boot.run.profiles=dev"
   ```

   ```powershell
   mvn -pl billing-service spring-boot:run "-Dspring-boot.run.profiles=dev"
   ```

   ```powershell
   mvn -pl api-dashboard spring-boot:run "-Dspring-boot.run.profiles=dev"
   ```

   ```powershell
   mvn -pl station-simulator spring-boot:run "-Dspring-boot.run.profiles=dev"
   ```

   Then open the dashboard at http://localhost:8084 and the API docs at
   http://localhost:8084/swagger-ui.html.

   Note: with `-pl` Maven needs the other modules built once first, so run `mvn -DskipTests install`
   (or `mvn verify`) before the first `spring-boot:run`.

4. Watch what happens. Events and completed sessions on Kafka (or in Kafka UI):

   ```powershell
   docker exec chargeflow-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic ocpp.station-events --from-beginning --property print.key=true
   ```

   ```powershell
   docker exec chargeflow-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic session.completed --from-beginning
   ```

   Sessions in Postgres, and live station state in Redis:

   ```powershell
   docker exec chargeflow-postgres psql -U chargeflow -c "select station_id, transaction_id, status, energy_wh from session.charging_session order by started_at desc limit 10"
   ```

   ```powershell
   docker exec chargeflow-redis redis-cli hgetall chargeflow:station:CF-001
   ```

   Priced charge detail records (energy, start fee and idle fee lines add up to `amount`):

   ```powershell
   docker exec chargeflow-postgres psql -U chargeflow -c "select station_id, energy_wh, idle_minutes, energy_amount, start_fee, idle_fee, amount, currency, tariff_version from billing.charge_detail_record order by created_at desc limit 10"
   ```

   Records that could not be processed end up on `ocpp.station-events.dlt` and `billing.cdr-created.dlt`
   (session service) or `session.completed.dlt` (billing).

### Station authentication (optional)

By default any station id that matches the pattern may connect. To require HTTP Basic credentials
(OCPP security profile 1; username = station id, password = a per-station secret; TLS is the ingress'
job, see [ADR 0010](docs/adr/0010-authentication.md)), start the gateway with
`STATION_AUTH_ENABLED=true` (property `chargeflow.gateway.station-auth.enabled`). Then create a secret
for each station with the session service; the secret is returned once and a second call rotates it:

```powershell
curl -X PUT http://localhost:8082/admin/stations/CF-001/credential
# {"stationId":"CF-001","secret":"<43 characters>"}
```

Start the simulator with `STATION_PASSWORD=<secret>` (property `chargeflow.simulator.station-password`;
all simulated stations send that one password and each secret is random, so with this property run one station, e.g. `--chargeflow.simulator.stations=1`). Alternatively set `chargeflow.simulator.station-password-seed` (env `STATION_PASSWORD_SEED`): the simulator then derives one password per station from it (`StationSecrets` in `common`), and session-service stores the matching hashes for `CF-001`..`CF-00N` at startup when `DEMO_STATIONS_SEED` has the same value, so one process can run several authenticated stations without any `PUT .../credential` call ([ADR 0019](docs/adr/0019-in-cluster-simulator.md)).
With `AUTH_ENABLED=true` on the session service the `/admin` call needs a token with role `admin`.

### Cards, fleets and monthly spend limits

The session service owns the RFID cards. A card, or all cards of a fleet together, can have a monthly
limit; once the spend of the current calendar month (UTC) reaches it, the card goes to `LIMIT_REACHED`
and the gateway rejects it until the next month or until the limit is raised. Limits are soft: they are
checked when billing has priced a finished session, and a running session is never stopped. Only CDRs
in the limit's currency count. See [ADR 0011](docs/adr/0011-card-spend-limits.md).

```powershell
$h = "Authorization: Bearer $env:CHARGEFLOW_ADMIN_TOKEN"   # only needed with AUTH_ENABLED=true

# a fleet with a shared limit of 500.00 EUR per month
curl -X POST http://localhost:8082/admin/fleets -H $h -H "Content-Type: application/json" `
  -d '{"name":"Acme Logistics","monthlyLimit":500.00,"currency":"EUR"}'
# {"id":"<fleet id>","name":"Acme Logistics","monthlyLimit":500.00,"currency":"EUR"}

# create or replace a card: status ACCEPTED or BLOCKED; owner, fleet and own limit are optional
curl -X PUT http://localhost:8082/admin/cards/CARD-001 -H $h -H "Content-Type: application/json" `
  -d '{"status":"ACCEPTED","ownerName":"Dana Driver","fleetId":"<fleet id>","monthlyLimit":150.00,"currency":"EUR"}'

# all cards with their status and this month's spend per currency (role read is enough)
curl http://localhost:8082/admin/cards -H $h
```

A `PUT` re-evaluates the card at once, so raising a limit puts a `LIMIT_REACHED` card back into service
immediately. Negative limits, more than two decimals, or a limit without a currency are rejected with
`400` (`application/problem+json`); a duplicate fleet name is `409`.

## Authentication

Three credentials, all off by default for local runs and on in `values-azure.yaml`
([ADR 0010](docs/adr/0010-authentication.md)):

| Who | Where | Header | Configured as |
|---|---|---|---|
| Operators, dashboards | `/api/**` (api-dashboard), `/admin/**` (session-service) | `Authorization: Bearer <token>` | `AUTH_ENABLED=true`, `AUTH_TOKENS_0_NAME`, `AUTH_TOKENS_0_SHA256` (SHA-256 hex of the token), `AUTH_TOKENS_0_ROLES` (`read`: GET/HEAD/OPTIONS; `admin`: everything) |
| Roaming partners | `/ocpi/**` (ocpi-service) | `Authorization: Token <base64 of the token>` | same variables, scheme `Token`, role `read` |
| Charging stations | OCPP WebSocket `/ocpp/<stationId>` | `Authorization: Basic base64(<stationId>:<secret>)` (OCPP security profile 1) | `STATION_AUTH_ENABLED=true` on the gateway; secrets issued by `PUT /admin/stations/{id}/credential` |

Only hashes are configured; the plain tokens never appear in configuration, images or logs. `/actuator/**`
stays open inside the cluster for probes and Prometheus, and is not routed by the Azure ingress. A
missing or unknown credential is `401`, a known token without the role `403` (`application/problem+json`;
OCPI answers with its own envelope, `status_code` 2000).

```powershell
$h = '<ingress host>'                           # on Azure: terraform -chdir=deploy/terraform/addons output -raw ingress_host
curl.exe -s -H "Authorization: Bearer $apiToken" "https://$h/api/cdrs?size=1"
curl.exe -s -X PUT -H "Authorization: Bearer $apiToken" "https://$h/admin/stations/CF-001/credential"
$b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($ocpiToken))
curl.exe -si -H "Authorization: Token $b64" "https://$h/ocpi/cpo/2.2.1/cdrs?limit=1"   # X-Total-Count
curl.exe -s -o NUL -w "%{http_code}`n" "https://$h/api/stations"                       # 401
```

How the tokens are generated and stored on Azure (Key Vault, only their SHA-256): [docs/azure.md](docs/azure.md#4-the-operator-secrets-before-the-addons-apply).

## REST API

Read-only; interactive docs at `/swagger-ui.html`, machine-readable at `/v3/api-docs` (not routed by the Azure
ingress: use `kubectl port-forward svc/api-dashboard` there). Timestamps are
ISO-8601 UTC. Errors are `application/problem+json`. See [ADR 0005](docs/adr/0005-read-api-and-dashboard.md).

| Endpoint | Description |
|---|---|
| `GET /api/stations` | All stations with live status from Redis (online flag, connectors, power) |
| `GET /api/stations/{id}` | One station plus its running sessions; 404 if unknown |
| `GET /api/sessions?stationId=&from=&to=&page=&size=` | Sessions, newest first; `from` inclusive / `to` exclusive on start time |
| `GET /api/cdrs?stationId=&from=&to=&page=&size=` | Charge detail records, newest first; time range on session end |
| `GET /api/anomalies?rule=&from=&to=&page=&size=` | Findings of the anomaly rules, newest first; time range on detection time |
| `GET /api/stats/summary` | Energy delivered, session counts, revenue per currency, stations online |

Paging: `page` is 0-based, `size` is 1-100 (default 20); responses carry `items`, `page`, `size`,
`totalItems`, `totalPages`.

`GET /api/anomalies` answers 500 until anomaly-service has run its Flyway migration (api-dashboard reads the
`anomaly` schema read-only and does not create it).

```powershell
curl "http://localhost:8084/api/sessions?stationId=CF-001&size=5"
```

The API holds no data of its own: it reads Redis and, over a read-only connection, the `session`,
`billing` and `anomaly` schemas. Authentication is off for local runs and on in the Azure values; see
[Authentication](#authentication).

Pricing: a tariff is `price_per_kwh`, an optional `start_fee` and an optional `idle_fee_per_min`
(charged for each full minute the car stays plugged in after charging ended). Sessions are priced
with the tariff in force when they started; change prices by inserting a new `billing.tariff` row
with a higher `version` and a later `valid_from`. See [ADR 0004](docs/adr/0004-billing-model.md).

Metrics: the gateway exposes connected stations, messages by action/outcome and errors by code at
http://localhost:8080/actuator/metrics (`chargeflow.gateway.*`); the session service exposes
`chargeflow.session.events` (by event type and outcome: applied, duplicate, ignored) at
http://localhost:8082/actuator/metrics; billing exposes `chargeflow.billing.sessions` (billed,
duplicate) and `chargeflow.billing.outbox.*` (pending, published, failures) at
http://localhost:8083/actuator/metrics.

Live state in Redis (`chargeflow:station:{id}`): `status`, `lastHeartbeat`, `lastSeen`,
`activeSessionId`, `latestPowerW`, `latestEnergyWh`, plus per-connector status, session and power.
The key `chargeflow:station:{id}:online` expires 3 minutes after the last message.

Connection defaults match `docker-compose.yml` (Kafka `localhost:9092`, Postgres `localhost:5432`
db/user/password `chargeflow`, Redis `localhost:6379`). Everything is overridable through environment
variables (`KAFKA_BOOTSTRAP_SERVERS`, `REDIS_HOST`, `REDIS_PORT`, `DB_URL`, `DB_USER`, `DB_PASSWORD`,
`GATEWAY_URL`, `SERVER_PORT`). Nothing secret is committed: without the `dev` profile the database
password must be supplied as `DB_PASSWORD`; the `dev` profile only falls back to the local-development
value `chargeflow` when `DB_PASSWORD` is unset (`${DB_PASSWORD:chargeflow}`), so a `DB_PASSWORD` from the
environment always wins, as on Azure.

Tear down (add `-v` to also delete the database volume):

```powershell
docker compose down
```

## OCPI 2.2.1 (roaming)

`ocpi-service` (port 8085) is the CPO side of OCPI 2.2.1 for roaming partners, pull only: a partner
reads our charging locations and the CDRs of sessions on them. See
[ADR 0012](docs/adr/0012-ocpi-slice.md) for what is in scope and what is not (no credentials
handshake, no push, no Sessions, Tariffs or Tokens modules).

| Endpoint | Description |
|---|---|
| `GET /ocpi/versions` | The one version offered, `2.2.1`, with its details URL |
| `GET /ocpi/2.2.1` | Version details: `locations` and `cdrs`, both role `SENDER` |
| `GET /ocpi/cpo/2.2.1/locations?offset=&limit=&date_from=&date_to=` | Locations with one EVSE per connector and its live status |
| `GET /ocpi/cpo/2.2.1/locations/{location_id}` | One Location; `404` with `status_code` 2003 if unknown |
| `GET /ocpi/cpo/2.2.1/cdrs?offset=&limit=&date_from=&date_to=` | CDRs of stations that have a location, oldest first |

Every answer is the OCPI envelope `{"data": ..., "status_code": 1000, "status_message": "Success",
"timestamp": "..."}`. Lists are paginated: `limit` defaults to 50 and is capped at 100 (`X-Limit`
says so), `date_from` (inclusive) and `date_to` (exclusive) filter on `last_updated`, and the response
carries `X-Total-Count` and, when there is more, `Link: <...>; rel="next"`. A bad parameter (`limit=0`,
a negative `offset`, an unparsable date) is HTTP 200 with `status_code` 2001.

Locations are operator data in the table `ocpi.station_location` (owned by this service; the `dev`
profile seeds fictional Berlin addresses for `CF-001`..`CF-003` and the smoke-test station `CF-004`). A station without a row is not
published, and its CDRs are left out (counted in `ocpi_cdr_skipped_total` and logged at WARN).
The party identity is `chargeflow.ocpi.country-code` / `party-id` (`OCPI_COUNTRY_CODE`,
`OCPI_PARTY_ID`), and `OCPI_BASE_URL` sets the public URL used in responses.

```powershell
curl http://localhost:8085/ocpi/versions
curl "http://localhost:8085/ocpi/cpo/2.2.1/cdrs?limit=2" -i   # X-Total-Count, X-Limit, Link
```

With `AUTH_ENABLED=true` every OCPI path (the versions endpoints too) needs
`Authorization: Token <base64 of the token>`; configure the token as its SHA-256 with role `read`
(`AUTH_TOKENS_0_NAME=partner`, `AUTH_TOKENS_0_SHA256=<sha256 hex of the token itself>`,
`AUTH_TOKENS_0_ROLES=read`). A missing or wrong token is `401` with the OCPI envelope
(`status_code` 2000). On kind the service has no NodePort:
`kubectl --context kind-chargeflow -n chargeflow port-forward svc/ocpi-service 8085`.

## Transaction anomalies

`anomaly-service` (port 8086) reads `session.completed` in its own consumer group and runs three
rules over every session. A finding is one row in `anomaly.anomaly`, at most one per session and
rule, listed by `GET /api/anomalies` on the API. Why rules and not a model, the thresholds and the
blind spots are in [ADR 0013](docs/adr/0013-anomaly-rules.md).

| Rule | Severity | Fires when | Setting |
|---|---|---|---|
| `IMPLAUSIBLE_POWER` | HIGH | average power from start to the end of charging is above the limit (a window under the minimum is ignored) | `chargeflow.anomaly.max-power-kw` (350), `min-charging-seconds` (10) |
| `OVERLAPPING_CARD_USE` | HIGH | the same card is in use at two different stations at once (touching intervals do not count) | `chargeflow.anomaly.overlap-lookback` (48h) |
| `IDLE_ZERO_ENERGY` | MEDIUM | no energy was delivered and the session lasted longer than the threshold | `chargeflow.anomaly.idle-zero-energy-minutes` (30) |

Set a threshold with the matching environment variable, for example `CHARGEFLOW_ANOMALY_MAX_POWER_KW=150`.
`OVERLAPPING_CARD_USE` only compares sessions that started at most `chargeflow.anomaly.overlap-lookback`
(48h) before the new one, and lists at most 10 overlapped sessions plus their count in the finding.
Each simulated station uses one fixed card for its lifetime (`id-tags[(n - 1) % id-tags.size()]` for station
`CF-<n>`, also when `first-station-index` is not 1), so
normal simulator traffic raises no findings; with more stations than `id-tags` the simulator logs a
warning, because shared cards can then overlap.

```powershell
curl "http://localhost:8084/api/anomalies?rule=OVERLAPPING_CARD_USE&size=5"
```

### Optional: LLM explanations (off by default)

A new anomaly can get a two-sentence plain-language hint in `anomaly.explanation`, written by a Claude
model. It is advisory text only: no rule reads it, and a failed call just leaves it empty. Enabling it
sends rule name, severity and numbers (kWh, minutes, kW; no card, session or station ids) to Anthropic,
so decide that first: [ADR 0014](docs/adr/0014-llm-explanations.md).

```powershell
$env:CHARGEFLOW_ANOMALY_EXPLAINER_ENABLED = "true"
$env:ANTHROPIC_API_KEY = "<your key>"      # required when enabled, startup fails without it
mvn -pl anomaly-service spring-boot:run
```

`chargeflow.anomaly.explainer.model` (`claude-haiku-5-5`), `.timeout` (10s), `.max-concurrent` (4; the excess waits up to the
timeout, then is dropped, never retried) and `.base-url` tune it; the counters
`anomaly_explainer_requests_total`, `anomaly_explainer_failures_total` and `anomaly_explainer_dropped_total`
show usage. On
Kubernetes put the key in a Secret (`kubectl create secret generic anthropic --from-literal=api-key=...`)
and set `CHARGEFLOW_ANOMALY_EXPLAINER_ENABLED` for `anomaly-service`; the chart reads the key as an optional
Secret reference, so without the Secret the pod still starts.

## Run on Kubernetes (kind)

The same stack on a local Kubernetes cluster, packaged as two Helm charts:
`deploy/helm/chargeflow-infra` (single-node KRaft Kafka with its topics, Postgres 16 and Redis 7 as
StatefulSets) and `deploy/helm/chargeflow` (the seven services, one template ranged over
`services` in `values.yaml`). See [ADR 0009](docs/adr/0009-kubernetes-packaging.md).

Prerequisites:

- Docker Desktop (running) and `kubectl` (Docker Desktop ships it)
- kind: `winget install Kubernetes.kind`
- Helm (optional): `winget install Helm.Helm`. Without it, the script runs the `alpine/helm` image.
- Ports 8080, 8084 and 3000 free: stop `scripts/demo.ps1` or the compose `apps` profile first
  (3000 is mapped for Grafana, see [Observability](#observability-on-kind)).

```powershell
./scripts/kind-up.ps1      # create cluster "chargeflow", build and load the images, install both charts
./scripts/kind-smoke.ps1   # end-to-end check, including a rolling restart (prints PASS/FAIL)
./scripts/kind-down.ps1    # delete the cluster and its data
```

`kind-up.ps1` takes a few minutes the first time (image builds); `-SkipBuild` reuses the images.
The dashboard is then at http://localhost:8084 and the gateway accepts stations at
`ws://localhost:8080/ocpp/<stationId>` (NodePorts 30084 and 30080, mapped in
`deploy/kind/kind-config.yaml`). Everything runs in namespace `chargeflow` on context
`kind-chargeflow`:

```powershell
kubectl --context kind-chargeflow -n chargeflow get pods
kubectl --context kind-chargeflow -n chargeflow logs deploy/session-service
```

`kind-smoke.ps1` waits for the rollouts and for three completed sessions, checks
`GET /ocpi/versions` through a short-lived port-forward to `svc/ocpi-service`, checks that every service
runs as uid 10001 with a read-only root filesystem, restarts session-service and ocpp-gateway while
the simulator runs, then stops the simulator (it is left scaled to 0) and asserts that every completed
session has exactly one CDR.

The services run with the `dev` profile (`global.springProfiles`), so the demo cards and tariffs are
seeded. The database password comes from the Secret `chargeflow-db`, which `kind-up.ps1` creates with
the local-development password `chargeflow`; on a real cluster, provide that Secret yourself and set
`global.springProfiles` to a profile without seed data. Setting `db.existingSecret=""` makes the chart
create the Secret from `db.password` (demo only). The pods start in any order: services
that need Postgres (session, billing, api) wait for it in Flyway (60 retries, 10 s apart) and stay not
ready; the startup probe allows 650 s (`global.startupFailureThreshold`, 130 x 5 s) so they are not
killed meanwhile, and they become ready once the infrastructure is installed. If it is still missing
after that, Kubernetes restarts the pod.

### Observability on kind

Metrics, traces and the event-latency SLO ([ADR 0007](docs/adr/0007-observability-stack.md)):

```powershell
./scripts/kind-up.ps1 -WithObservability   # adds Prometheus, Alertmanager, Grafana and Tempo
```

This installs two pinned third-party charts into namespace `observability` before the apps:
`kube-prometheus-stack` 94.3.0 (values: `deploy/observability/kube-prometheus-stack.values.yaml`) and
Tempo single binary from `grafana-community/tempo` 3.2.1 (`deploy/observability/tempo.values.yaml`;
the old `grafana/tempo` chart is deprecated). The application chart is then installed with
`metrics.serviceMonitor.enabled=true` (a ServiceMonitor scraping `/actuator/prometheus` of every
service, the SLO `PrometheusRule` from `deploy/helm/chargeflow/files/slo-rules.yaml` and the Grafana
dashboard `deploy/observability/dashboards/chargeflow-slo.json` as a ConfigMap) and
`tracing.enabled=true` (every service exports OTLP/HTTP to `http://tempo.observability:4318/v1/traces`,
10 % of traces sampled, `tracing.sampling`). A cluster created before port 3000 was added to
`deploy/kind/kind-config.yaml` must be recreated (`kind-down.ps1`) to reach Grafana.

- **Grafana:** http://localhost:3000, no login needed (anonymous read-only Viewer, which may also use
  Explore). Dashboard *ChargeFlow: event-latency SLO*: SLI over 28 days, error budget remaining, SLI
  over 5 m and 1 h, p50/p95/p99 latency, Kafka consumer lag, connected stations and messages by
  outcome. Traces: Explore, data source *Tempo*, e.g. TraceQL `{resource.service.name="ocpp-gateway"}`.
  The admin password is generated by the Grafana chart (nothing is stored in this repository):
  `kubectl --context kind-chargeflow -n observability get secret grafana -o jsonpath="{.data.admin-password}"`
  (base64).
- **Prometheus:** `kubectl --context kind-chargeflow -n observability port-forward svc/kps-prometheus 9090`,
  then http://localhost:9090 (Status, Targets: the `serviceMonitor/chargeflow/chargeflow/0` pool).

The SLO: 99 % of station events applied by session-service within 2 s of the gateway receiving
them, over 28 days. Recording rules `chargeflow:session_event_latency:good_ratio_5m`, `_1h` and `_28d`
hold the SLI; alert `EventLatencySLOFastBurn` (severity `page`) fires when more than 14.4 x the 1 %
budget is being spent on both the 5 m and 1 h windows for 2 minutes. Alertmanager has no receiver
configured for `severity: page` (only the null receiver), so the alert fires but nobody is paged.
Query the SLI:

```powershell
curl.exe -s "http://localhost:9090/api/v1/query?query=chargeflow:session_event_latency:good_ratio_5m"
```

![Grafana SLO dashboard on kind](docs/images/grafana-slo-dashboard.png)

A sampled trace follows one event from the gateway through Kafka to session-service and on to
billing-service:

![Tempo trace: ocpp-gateway, session-service, billing-service](docs/images/tempo-trace-gateway-session-billing.png)

The rules have promtool unit tests:

```powershell
docker run --rm -v ${PWD}/deploy/helm/chargeflow/files:/r --entrypoint promtool prom/prometheus:v3.16.0 test rules /r/slo-rules.test.yaml
```

### Load test

A k6 script drives the gateway with virtual OCPP stations; results and the hardware they were measured
on are in [docs/performance.md](docs/performance.md). The current numbers are from the Phase 3 build, including
the CDR spend listener (`session-service-spend`). On kind, session-service runs 6 listener threads and a
Hikari pool of 16 (the load-test numbers were measured with 12); Azure pins 3 and 3 ([ADR 0017](docs/adr/0017-transaction-counter-and-retention.md)).

```powershell
./scripts/kind-up.ps1 -WithObservability
./scripts/load-test.ps1 -Stations 1 -Duration 20s -Ramp 5s   # smoke
./scripts/load-test.ps1 -Stations 300 -Duration 5m            # ramp 1 min, hold 5 min
```

`load-test.ps1` scales the simulator and `anomaly-service` (every k6 VU uses one card, so it would only
report overlaps) to 0 for the run (and restores them), runs `grafana/k6:2.4.0` in
Docker on the `kind` network against the gateway NodePort, waits until the consumers' committed
Kafka lag is 0, port-forwards Prometheus for the test window, and writes
`load/results/<timestamp>-<n>st.json` (k6 summary) and `.cluster.json` (SLI, consumer lag, per-pod
CPU and memory, Hikari, Kafka listener timings). Exit codes:

- k6's own code when a k6 threshold fails (99; the thresholds are p95 call round trip < 500 ms and
  checks > 99 %)
- 97 when the consumers did not drain within `-DrainMinutes`
- 98 when the window SLI is below `-SloTarget` (default 0.99)
- 0 otherwise

The k6 script also takes optional `STATION_ID`, `STATION_PASSWORD` (Basic auth on the handshake), `ID_TAG`,
`MAX_SESSIONS`, `RTT_P95_MS` and a `wss://` `GATEWAY_URL`; `scripts/azure-smoke.ps1` uses them for one real
station. Without them the load test behaves exactly as before.

## Azure deployment

**Runbook: [docs/azure.md](docs/azure.md)**, in the exact order (state storage, Terraform, operator
secrets, Argo CD, first promotion, station credential, TLS, smoke test, teardown, cost levers). The first
real apply (2026-12-02) followed it and passed the smoke test; its results are recorded in that file. A
second apply the same day ran the dashboard in a browser through the ingress with a production Let's
Encrypt certificate, the demo token, the demo traffic script and smoke checks 18 and 19: all worked (also
recorded there). Not yet run on Azure: the staging certificate fallback and Let's Encrypt rate limits across
many repeated deployments.

**One command instead of the eleven steps:** `pwsh scripts/azure-deploy.ps1 -Phase All` deploys (hidden prompts for
the three tokens, at least 32 random characters each; typed confirmation before each apply; the AKS API server limited
to your public IPv4 unless `terraform.tfvars` says otherwise) and `-Destroy` tears down, including the GitHub variables
and the AKS rolling-upgrade hang; `-DryRun` shows every command with secrets masked. It is written and tested with
`-SelfTest`/`-DryRun`, then ran for real on 2026-12-05 (deploy and a clean teardown; two bugs it found are fixed; the smoke test, the images re-run path and the rolling-upgrade cancel path were not exercised; [docs/azure.md](docs/azure.md#one-command-deploy-scriptsazure-deployps1)).

Demo data for the dashboard: with `simulator.enabled` (on in `values-azure.yaml`, [ADR 0019](docs/adr/0019-in-cluster-simulator.md))
the cluster runs three simulated stations itself. The alternative is `scripts/azure-demo-traffic.ps1 -Host <ingress_host>`,
which starts a few simulated stations in local Docker against the deployed gateway (needs a trusted
certificate; `-Stop` removes them; it rotates the secrets of `CF-001`..`CF-00N`, so use it only with the in-cluster simulator off).

- **Infrastructure** ([deploy/terraform](deploy/terraform/README.md), [ADR 0015](docs/adr/0015-azure-target.md)):
  AKS (Free tier, two `Standard_D2s_v5` nodes, web application routing NGINX, Key Vault CSI driver,
  workload identity), ACR, Key Vault, PostgreSQL Flexible Server, Azure Managed Redis and Event Hubs
  (Kafka endpoint), the data services on private networking only. A second root, `deploy/terraform/addons`,
  installs Argo CD.
- **Chart values**: `deploy/helm/chargeflow/values-azure.yaml` runs the same chart against the managed
  backends, secrets synced from Key Vault into the Secret `chargeflow-backends`, one public HTTPS host
  (`/ocpp`, `/api`, `/ocpi`, `/admin`, and the dashboard page at `/` behind an in-page token form,
  [ADR 0018](docs/adr/0018-azure-dashboard-access.md); no `/actuator`) with a Let's Encrypt certificate, images from ACR
  tagged by `deploy/azure/image-tag.yaml`. Offline check: `./scripts/helm-azure-check.ps1`.
- **Postgres roles** ([ADR 0021](docs/adr/0021-postgres-service-roles.md)): on Azure each database service
  logs in as its own role, which owns only its own schema; ocpi-service and the dashboard only read what they
  read. The Argo CD hook Job `db-roles` creates the roles before the services start, and the JDBC
  connections check the server certificate (`sslmode=verify-full`). kind keeps the single local login.
  The Job runs as its own workload identity and reads the administrator password from a Key Vault of its
  own, so no service pod can mount it ([ADR 0022](docs/adr/0022-db-admin-identity.md)).
- **NetworkPolicies** ([ADR 0020](docs/adr/0020-network-policies.md)): `networkPolicy.enabled` (on in
  `values-azure.yaml`; AKS enforces them with Cilium) denies all ingress to the ChargeFlow pods except
  NGINX to the four Ingress backends and station-simulator to ocpp-gateway (plus Prometheus when the
  ServiceMonitor is on), so no other pod in the cluster reaches a service or its `/actuator`. Egress is not
  restricted (the ADR says why). Off on kind: kindnet does not enforce NetworkPolicy.
- **In-cluster demo stations** ([ADR 0019](docs/adr/0019-in-cluster-simulator.md)): with `simulator.enabled`
  (on in `values-azure.yaml`) a station-simulator pod runs `CF-001`..`CF-003` against the gateway, with
  station secrets derived from the Key Vault secret `simulator-seed`. Run on Azure on 2026-12-04 (results in
  the runbook); growth over days is not measured yet.
- **GitOps** ([ADR 0016](docs/adr/0016-gitops-argocd.md)): Argo CD syncs `deploy/argocd` (cert-manager,
  the ClusterIssuer, the chart) from `main`; CI never touches the cluster.

```mermaid
flowchart LR
    PUSH(["push to main"]) --> IMG["images.yml: build, Trivy scan,<br/>push GHCR + ACR (OIDC)"]
    IMG --> PROM["promote job: commit<br/>deploy/azure/image-tag.yaml"]
    PROM --> GIT[("git main")]
    GIT -- "polled" --> ARGO["Argo CD on AKS"]
    ARGO -- "sync chart with the new tag" --> AKS["ChargeFlow pods"]
    ACR[("ACR")] -- "AcrPull" --> AKS
    IMG --> ACR
```

`scripts/azure-smoke.ps1 -Host <ingress host> -StationId CF-001 ...` checks a deployment end to end through
its public host: one real OCPP session over `wss://` with Basic auth, the CDR in `/api/cdrs` and in OCPI,
no anomaly, and that actuator, unauthenticated API calls and unauthenticated stations are refused; it
also checks that the dashboard files load without a token and, with `-DemoToken`, that the demo token is
read-only (`-DryRun` and `-SelfTest` work offline).

## Continuous integration

`.github/workflows/ci.yml` runs `mvn verify` (unit, integration and end-to-end tests).
`.github/workflows/terraform.yml` runs the static checks of the Azure code (terraform fmt/validate of
both roots, tflint, checkov, `scripts/terraform-policy-check.ps1`, `scripts/argocd-check.ps1`); it never
plans or applies. Every third-party action is pinned to a full commit SHA (the version is in a comment beside
it), so a moved or hijacked tag cannot change what runs; `.github/dependabot.yml` proposes weekly updates for the
actions, the Maven dependencies and the base images. `.github/workflows/images.yml` covers the container side, in four jobs:

- **images**: builds the seven service images from `docker/service.Dockerfile` (one matrix entry per
  module) and scans each with Trivy. Any fixable `HIGH` or `CRITICAL` vulnerability fails the job.
  On pushes to `main` only, the job then pushes `ghcr.io/<owner>/chargeflow-<module>:<sha>` and
  `:main`; pull requests build and scan but never log in or push. Only this job has `packages: write`.
  The pushed image is the scanned one (re-tagged, not rebuilt). Fixable findings in the Spring Boot BOM
  are patched by version overrides in the root `pom.xml` (currently lz4 and snappy, which kafka-clients
  pulls in; Boot 4.2 already ships fixed Jackson, Netty, Tomcat and PostgreSQL driver versions); the few findings with no fix on the supported line are listed in `.trivyignore`, each
  with its reason and a review-by date. Once the Azure repository variables exist, the same scanned
  image is also pushed to ACR as `<acr>/chargeflow-<module>:<sha>` (OIDC login, no stored secret).
- **promote** (pushes to `main` with the Azure variables set): after every image is in ACR, commits the
  SHA to `deploy/azure/image-tag.yaml` (`[skip ci]`), which Argo CD then rolls out.
- **charts**: `helm lint` and `helm template | kubeconform` for both charts (the app chart also with
  the observability flags of `kind-up.ps1 -WithObservability`, and with `values-azure.yaml` plus
  placeholder environment values), the render assertions of `scripts/helm-azure-check.ps1`, then
  `promtool check rules` and `promtool test rules` on the SLO rules.
- **kind smoke test**: runs after the `charts` job and is deliberately not gated on the image scan
  (`needs: [charts]`); it creates the kind cluster, builds and loads the images
  with `scripts/kind-up.ps1` and runs `scripts/kind-smoke.ps1`. The pod logs are uploaded as the
  `kind-logs` artifact when it fails.

## Simulator configuration

Set under `chargeflow.simulator` in `station-simulator/src/main/resources/application.yml` (or as
command-line/environment overrides):

| Property | Default | Meaning |
|---|---|---|
| `stations`, `connectors-per-station` | 3, 2 | Fleet size; ids are `CF-001`, `CF-002`, ... |
| `first-station-index` | 1 | Number of the first station; with `stations` the ids are `CF-<n>`..`CF-<n+stations-1>`, so several simulators can each be a different station |
| `message-interval` | 5s | Real time between MeterValues |
| `time-acceleration` | 60 | 1 real second = 60 simulated seconds of charging |
| `meter-values-per-session` | 12 | Length of a session |
| `sessions-per-station` | 0 | 0 = run forever |
| `seed` | unset | Set for a deterministic run |
| `station-password` | empty | Send HTTP Basic credentials (user = station id) when set |
| `station-password-seed` | empty | At least 32 characters: derive a different password per station from it (explicit `station-password` wins) |
| `failure.disconnect-probability` / `fault-probability` / `duplicate-probability` | 0 | Per-tick failure injection |

## Tests

- Unit tests: `*Test`, run by Surefire (frame parsing, payload validation, request handling,
  simulator scenarios and energy model).
- Integration tests: `*IT`, run by Failsafe during `mvn verify` with Testcontainers (Docker must be
  running). `OcppGatewayIT` drives the real gateway with a WebSocket client against Kafka and Redis.
  `SessionServiceIT` feeds events into Kafka and checks Postgres, Redis, `session.completed` and the
  dead-letter topic (redelivery, out-of-order events, poison messages, online-flag expiry).
  `BillingServiceIT` checks pricing and rounding end to end, that a replayed session yields exactly
  one CDR (and that the database itself refuses a second one), tariff versioning, dead-lettering, and
  that the outbox survives a broker outage. `PricerTest` covers the pricing rules and rounding.
  `ApiIT` runs the API against real Postgres and Redis (tables built from the other services' own
  migrations) and checks pagination, filters, stats, OpenAPI, the dashboard and read-only access;
  `ApiControllersTest` (MockMvc) covers request validation and error responses.
  `OcpiApiIT` runs the OCPI interface with token authentication on against real Postgres and Redis
  (versions, Locations with live EVSE status, CDR paging with `Link`/`X-Total-Count`, date filters,
  status 2001 and 401 envelopes, CDRs without a location left out); `CdrMapperTest` and
  `EvseStatusMapperTest` cover the CDR units and the OCPP-to-OCPI status table.
  `AnomalyIT` (anomaly-service) feeds `session.completed` into Kafka and checks the `anomaly` rows in
  Postgres (an implausible session delivered twice gives one row, a poison payload reaches
  `session.completed.dlt` and the consumer carries on); the three rule tests, and `NormalTrafficTest`
  (50 dev-scenario sessions, zero findings), run without containers. `ApiIT` also covers
  `GET /api/anomalies` (paging, rule and time filters).
- End-to-end test: `PipelineE2EIT` (module `e2e`) starts the real gateway, session, billing and API
  jars and the simulator as separate processes against Kafka, Postgres and Redis containers. After the
  simulator has run 6 sessions it recomputes, independently, what each session should have delivered
  and cost from the raw `ocpp.station-events` stream, and checks that Postgres, `billing.cdr-created`
  and the API agree: 6 sessions, 6 CDRs, correct energy, idle time and amounts, nothing dead-lettered.
  It runs last in `mvn verify` because it launches the jars the other modules build. To run it alone:

  ```powershell
  mvn -DskipTests package
  mvn -pl common,e2e verify
  ```

  To skip it (and everything else that needs Docker) while developing: `mvn verify -DskipITs`.

CI (`.github/workflows/ci.yml`) runs `mvn -B verify` on every push and pull request.

## Status and what comes next

Phase 1 delivers the full event-driven path from OCPP station to priced charge detail record, with
tests at every level.

Phase 2 makes the services run on Kubernetes and makes them observable:

- container images ([ADR 0006](docs/adr/0006-container-images.md))
- Prometheus, Grafana and Tempo with the event-latency SLO ([ADR 0007](docs/adr/0007-observability-stack.md))
- a consumer failure policy that pauses on outages instead of dead-lettering ([ADR 0008](docs/adr/0008-consumer-failure-policy.md))
- Helm charts and kind ([ADR 0009](docs/adr/0009-kubernetes-packaging.md))
- CI image builds with Trivy scans and a kind smoke test
- a k6 load test with published, measured numbers ([docs/performance.md](docs/performance.md))
- a seeded transaction-id counter (session-service raises it to the highest stored id plus a headroom of
  100000 at startup and every minute; the gateway answers `InternalError` while the key is missing) and hourly
  retention of `processed_event` (14 days) and published `outbox` rows (7 days), at most 500,000 rows per run
  ([ADR 0017](docs/adr/0017-transaction-counter-and-retention.md))

Phase 3 makes it a networked product and puts it on Azure:

- token authentication for the API, admin and OCPI endpoints, and OCPP security profile 1 for stations
  ([ADR 0010](docs/adr/0010-authentication.md))
- driver and fleet cards with monthly (soft) spend limits ([ADR 0011](docs/adr/0011-card-spend-limits.md))
- OCPI 2.2.1 Locations and CDRs for roaming partners, pull only ([ADR 0012](docs/adr/0012-ocpi-slice.md))
- transaction anomaly rules, with optional LLM explanations that are off by default
  ([ADR 0013](docs/adr/0013-anomaly-rules.md), [ADR 0014](docs/adr/0014-llm-explanations.md))
- the Azure target: Terraform for AKS and the managed backends, Key Vault secret sync, ingress with TLS
  ([ADR 0015](docs/adr/0015-azure-target.md)), Argo CD and image promotion by commit
  ([ADR 0016](docs/adr/0016-gitops-argocd.md)), the runbook and smoke test ([docs/azure.md](docs/azure.md))

Not done yet: a long-running Azure deployment (growth over days, behaviour after node restarts), OCPI registration and push, a production profile without seed data, multi-region.
[docs/architecture.md](docs/architecture.md) lists the known limits. The load test saturated
session-service's three serial Kafka listener threads at 600 stations. With 6 threads (one per partition) the
SLI rose from 0.0928 to 0.5134 at 600 stations and from 0.9310 to 1 at 300, with the per-event time hardly
changing: the evidence points to the thread count, not Postgres commit latency (one run per cell, evidence
not proof), and 600 stations still fails the SLO. Retention of `cdr_applied`, `card_spend`, `seen_session` and
`anomaly` does not exist yet, and after a Redis loss transaction ids restart 100000 above the stored maximum,
which leaves a residual only for a Kafka backlog bigger than that or the one minute before the next seed
([ADR 0017](docs/adr/0017-transaction-counter-and-retention.md)).

M1 Skeleton ✅ · M2 Gateway and simulator ✅ · M3 Session service ✅ · M4 Billing ✅ · M5 API and dashboard ✅ · M6 Polish and E2E ✅

P2: Container images ✅ · Metrics and tracing ✅ · Consumer failure policy ✅ · Helm on kind ✅ · Observability and SLO ✅ · CI images and scans ✅ · Load test ✅

P3: Authentication ✅ · Cards and spend limits ✅ · OCPI 2.2.1 ✅ · Anomaly rules ✅ · LLM explanations (optional) ✅ · Azure values ✅ · Terraform ✅ · Argo CD and promotion ✅ · Runbook and smoke ✅ · Real applies on Azure (four) ✅ · One-command deploy ✅
