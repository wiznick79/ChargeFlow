# ChargeFlow architecture

ChargeFlow is an event-driven backend for an EV charging network. Stations speak a subset of the public
OCPP 1.6J protocol over WebSocket; everything after the gateway is Kafka events, Postgres and Redis.
This document explains how the pieces fit and why they are built the way they are. Individual decisions
are recorded in [docs/adr](adr). For a quick visual overview open the interactive
[architecture map](architecture-map.html) (one HTML file, no server needed).

## System overview

```mermaid
flowchart LR
    SIM["station-simulator<br/>virtual stations"] -- "OCPP 1.6J<br/>WebSocket" --> GW["ocpp-gateway"]
    GW -- "ocpp.station-events<br/>key: stationId" --> SES["session-service"]
    SES -- "session.completed<br/>key: sessionId" --> BIL["billing-service"]
    SES -- "session.completed" --> ANO["anomaly-service"]
    ANO -- "findings,<br/>seen sessions" --> PGA[("Postgres<br/>schema anomaly")]
    BIL -- "billing.cdr-created<br/>via outbox" --> SES

    GW <-. "cards, station secrets,<br/>tx ids, dedupe" .-> R[("Redis")]
    SES -- "live station state, online flag (TTL),<br/>card set, station secret hashes" --> R
    SES -- "sessions, cards, fleets, spend,<br/>station credentials" --> PGS[("Postgres<br/>schema session")]
    BIL -- "tariffs, CDRs,<br/>outbox" --> PGB[("Postgres<br/>schema billing")]

    API["api-dashboard<br/>REST + static UI"] -- "read" --> R
    API -- "read-only" --> PGS
    API -- "read-only" --> PGB
    API -- "read-only" --> PGA
    USER(["operator / browser<br/>Bearer token"]) --> API
    USER -- "/admin (cards, station secrets)" --> SES

    OCPI["ocpi-service<br/>OCPI 2.2.1 CPO, pull"] -- "locations" --> PGO[("Postgres<br/>schema ocpi")]
    OCPI -- "read-only CDRs,<br/>connector ids" --> PGB
    OCPI -- "read-only" --> PGS
    OCPI -- "live EVSE status" --> R
    PARTNER(["roaming partner (eMSP)<br/>Token"]) --> OCPI

    GW -. "failed records" .-> DLT1[["ocpp.station-events.dlt"]]
    SES -. "failed records" .-> DLT1
    BIL -. "failed records" .-> DLT2[["session.completed.dlt"]]
    ANO -. "failed records" .-> DLT2
    SES -. "failed CDRs" .-> DLT3[["billing.cdr-created.dlt"]]
```

| Service | Responsibility | Owns |
|---|---|---|
| `station-simulator` | Fake stations: boot, authorize, charge, stop; optional failure injection | – |
| `ocpp-gateway` | WebSocket server; checks station Basic auth (when on), validates OCPP frames, answers stations, publishes normalized events | Redis: cards and station secret hashes (read), transaction counter, reply dedupe |
| `session-service` | Builds sessions from events, keeps live station state, announces finished sessions; owns cards, fleets, monthly spend limits and station credentials (`/admin/**`) | Postgres `session.*`, Redis station state, card set and station secret hashes |
| `ocpi-service` | OCPI 2.2.1 CPO interface for roaming partners: versions, Locations (live EVSE status), CDRs; pull only (ADR 0012) | Postgres `ocpi.*` (station locations); reads `billing` and `session` read-only |
| `billing-service` | Prices finished sessions into CDRs, announces them through a transactional outbox | Postgres `billing.*` |
| `anomaly-service` | Runs three rules over finished sessions (implausible power, one card at two stations at once, long session without energy) and records findings (ADR 0013) | Postgres `anomaly.*` |
| `api-dashboard` | Read-only REST API (stations, sessions, CDRs, anomalies), OpenAPI docs, static dashboard | nothing (reads the others) |
| `common` | Event records, topic names, JSON config, OCPP frame and payload model, Redis key layout | – |

## One charging session, end to end

```mermaid
sequenceDiagram
    autonumber
    participant S as Station
    participant G as Gateway
    participant K as Kafka
    participant E as Session service
    participant B as Billing service
    participant D as Postgres / Redis

    S->>G: StartTransaction (CALL)
    G->>G: validate, allocate transactionId (Redis INCR)
    G->>K: TransactionStarted (key = stationId), wait for ack
    G-->>S: CALLRESULT (transactionId, idTagInfo)
    loop every few minutes
        S->>G: MeterValues
        G->>K: MeterValuesReceived
    end
    S->>G: StopTransaction
    G->>K: TransactionStopped
    G-->>S: CALLRESULT
    K->>E: events of this station, in order
    E->>D: one DB transaction: processed_event, session row, SessionCompleted publish
    E->>D: after commit: Redis station state
    E->>K: session.completed (key = sessionId)
    K->>B: SessionCompleted
    B->>D: one DB transaction: CDR (UNIQUE session_id) + outbox row
    B->>K: outbox relay publishes billing.cdr-created
```

The station gets its reply only after Kafka has acknowledged its event, so a reply means "stored".

## Kafka topics

| Topic | Key | Value | Partitions | Producer → consumer |
|---|---|---|---|---|
| `ocpp.station-events` | stationId | `StationEvent` | 6 | gateway → session-service (group `session-service`) |
| `session.completed` | sessionId | `SessionCompleted` | 6 | session-service → billing-service (group `billing-service`) and anomaly-service (group `anomaly-service`) |
| `billing.cdr-created` | sessionId | `ChargeDetailRecord` | 6 | billing-service → session-service (group `session-service-spend`, card spend limits) |
| `ocpp.station-events.dlt` | original key | original record + exception headers | 1 | session-service error handler |
| `session.completed.dlt` | original key | original record + exception headers | 1 | billing-service and anomaly-service error handlers |
| `billing.cdr-created.dlt` | original key | original record + exception headers | 1 | session-service error handler (spend listener) |

Values are JSON strings (written and read with one shared Jackson configuration), so a consumer never
depends on a Java class name carried in a header.

## Event schema

All station events extend the sealed interface `StationEvent` and are serialized with a `type`
discriminator. Every one carries `eventId` (UUID), `stationId`, `occurredAt` (when the station says it
happened, UTC), `receivedAt` (when the gateway received it, UTC) and `version` (integer, currently 1).

| `type` | Extra fields |
|---|---|
| `StationBooted` | `vendor`, `model`, `firmwareVersion` (optional) |
| `StationStatusChanged` | `connectorId` (0 = whole station), `status` (`AVAILABLE`, `PREPARING`, `CHARGING`, `FINISHING`, `UNAVAILABLE`, `FAULTED`), `errorCode` |
| `TransactionStarted` | `transactionId`, `connectorId`, `idTag`, `meterStartWh` |
| `MeterValuesReceived` | `connectorId`, `transactionId` (optional), `energyWh` (cumulative register), `powerW` (optional) |
| `TransactionStopped` | `transactionId`, `idTag` (optional), `meterStopWh`, `reason` (optional) |
| `StationHeartbeat` | – |

```json
{"type":"TransactionStarted","eventId":"5e24b6e7-2058-3695-bd46-a6333db6eb22","stationId":"CF-001",
 "occurredAt":"2026-11-30T19:05:18.506Z","receivedAt":"2026-11-30T19:05:18.534Z","version":1,
 "transactionId":2,"connectorId":1,"idTag":"CARD-003","meterStartWh":27884}
```

**`SessionCompleted`**: `eventId`, `sessionId`, `stationId`, `connectorId`, `idTag`, `startedAt`,
`stoppedAt`, `chargingEndedAt` (when energy last increased; the gap to `stoppedAt` is idle time),
`energyWh`, `version`.

**`ChargeDetailRecord`**: `id`, `sessionId`, `stationId`, `energyWh`, `amount` (decimal), `currency`,
`tariffVersion`, `createdAt`, `version`.

**Evolution rules.** Within a version only optional fields may be added; consumers ignore unknown
properties. Anything else (renaming, removing, changing meaning) bumps `version` and needs a
migration plan. `eventId` is deterministic where duplicates are possible (see below), so a re-sent
message always carries the same id.

## Data stores

**Postgres** (one instance, one schema per owning service, tables created by that service's Flyway migrations):

| Schema.table | Purpose |
|---|---|
| `session.charging_session` | One row per transaction, natural key `(station_id, transaction_id)`; status `ACTIVE` / `COMPLETED` / `INCOMPLETE` |
| `session.processed_event` | Idempotency ledger of consumed event ids; rows older than 14 days are deleted hourly (at most 500,000 per run) |
| `session.auth_card` | Source of truth for RFID cards: status (`ACCEPTED`, `BLOCKED`, `LIMIT_REACHED`), owner, fleet, monthly limit; eligible cards are synced to Redis |
| `session.fleet` | Fleets of cards with a shared monthly limit |
| `session.card_spend` | Spend per card, UTC calendar month and currency |
| `session.cdr_applied` | Idempotency ledger of counted CDR ids |
| `session.station_credential` | SHA-256 of each station's secret (OCPP security profile 1); published to Redis |
| `ocpi.station_location` | Address, position and time zone per station (the OCPI location); a station without a row is not published |
| `anomaly.seen_session` | Sessions the anomaly rules have evaluated (the overlap rule reads it); not pruned yet |
| `anomaly.anomaly` | One finding per session and rule, `UNIQUE (session_id, rule)`; `detail` is JSONB |
| `anomaly.processed_event` | Idempotency ledger of consumed event ids; rows older than 14 days are deleted hourly (at most 500,000 per run) |
| `billing.tariff` | Immutable, versioned price lists (`valid_from`) |
| `billing.charge_detail_record` | One row per session, `UNIQUE (session_id)`; stores the price breakdown and tariff version |
| `billing.outbox` | Announcements waiting to be relayed to Kafka; rows published more than 7 days ago are deleted hourly |

**Redis** (key layout in `dev.chargeflow.common.RedisKeys`):

| Key | Content |
|---|---|
| `chargeflow:cards` | Set of accepted RFID tags (neither blocked nor over a spend limit) |
| `chargeflow:station-secrets` | Hash station id -> SHA-256 hex of its secret, written by session-service, read by the gateway |
| `chargeflow:transaction-id` | Counter for network-wide transaction ids. Created and raised (never lowered) by session-service to `max(transaction_id)` in Postgres plus a headroom of 100000 (0 stays 0) at startup and every 60 s; the gateway only increments it while it exists and answers `InternalError` while it is missing ([ADR 0017](adr/0017-transaction-counter-and-retention.md)) |
| `chargeflow:stations` | Set of station ids ever seen |
| `chargeflow:station:{id}` | Hash: status, last heartbeat, active session id, latest power and energy, per-connector status/session/power |
| `chargeflow:station:{id}:online` | Flag with a TTL (3 minutes by default), refreshed by every message |
| `chargeflow:ocpp:reply:{station}:{uniqueId}` | Gateway's remembered reply (10 minutes) for duplicate detection |

## Design decisions and trade-offs

### Ordering: key by station
Events are keyed by `stationId`, so one station's events land on one partition and are consumed in
order; that order is what makes the session state machine simple. Stations proceed in parallel across 6
partitions. *Trade-offs:* there is no global order (none is needed); one very chatty station cannot be
spread over several consumers; the partition count caps consumer parallelism, and changing it later
remaps keys, so it is a one-time decision.

### At-least-once delivery, made safe by idempotency at every hop
Nothing in the pipeline promises exactly-once delivery; each hop makes duplicates harmless instead:

| Hop | How a duplicate is neutralized |
|---|---|
| Station → gateway (re-sent CALL) | Reply replay from Redis keyed by `stationId + uniqueId` plus a fingerprint of the payload; nothing is published twice |
| Gateway → Kafka (crash between publish and remembering the reply) | `eventId` is derived from `stationId + uniqueId + fingerprint`, so the re-publish has the same id |
| Kafka → session-service (redelivery) | `processed_event` insert in the same DB transaction as the effects; natural key `(station_id, transaction_id)` |
| session-service → billing (re-published `SessionCompleted`) | Deterministic `eventId`; `UNIQUE (session_id)` on the CDR |
| billing → consumers (outbox re-send) | CDR id is derived from the session id |

The fingerprint matters: stations restart their message counters on reboot, so a bare
`stationId + uniqueId` would mistake new messages for duplicates (this was found by running the
simulator twice; see ADR 0002).

### Cache TTL: "online" is a lease, not a fact
The online flag is a Redis key that every station message renews, with a 3-minute TTL (three missed
60-second heartbeats). When the station goes quiet the key expires and the station reads as offline
without any process having to notice. The last known state stays in the hash. Redis is a derived view:
it is updated after the database commit, and a Redis failure never fails event processing.

### Why no OCPP library
The supported subset is seven actions. Hand-writing frames, validation and replies is less code than
configuring a library, keeps the protocol visible in the repository, and lets the simulator and the
gateway share one wire model (`common`), so each is a conformance test for the other. *Trade-off:*
only the documented subset works; statuses such as `SuspendedEV` are rejected, and there are no
backend-to-station commands, smart charging or security profiles (Phase 1 non-goals).

### Outbox in billing, not in session-service
Billing writes a financial record and must announce it; losing the announcement, or announcing
something that never committed, is not acceptable, so it uses a transactional outbox with a polling
relay. session-service instead publishes `session.completed` inside its database transaction (before
commit) and relies on a retry plus a deterministic event id; a rare duplicate is cheaper than an outbox
there and is absorbed by billing's unique constraint (ADR 0003, ADR 0004).

### Money
`BigDecimal` and `NUMERIC` with an explicit scale (2) and `HALF_UP` rounding; each line is rounded on
its own and the total is the sum, enforced by a database check. Currency is stored with every CDR and
revenue is never summed across currencies. No `double` in the money path.

### Failure policy and the dead-letter topics
Session and billing classify every listener failure (ADR 0008):

- **Transient** (database unreachable, Kafka send not acknowledged; found anywhere in the cause chain):
  retried without a deadline, exponential back-off from 0.5 s capped at 30 s, and the whole listener
  container (every partition of the service) is paused while it backs off, because the dependency is
  down for all of them. An outage never dead-letters a good event; events wait in Kafka and are
  processed when the dependency is back.
- **Poison** (unparsable, contradictory, no applicable tariff): no retry, straight to the dead-letter
  topic together with the exception.
- **Anything else** (an unexpected exception, usually a bug): retried for
  `chargeflow.<session|billing>.retry.max-elapsed` (default 32 s), then dead-lettered, so a bad record
  cannot block its partition forever. The back-off only sleeps the failing consumer thread; the other
  consumers of the service keep going.

*Trade-off:* a permanent failure that is misclassified as transient stalls the whole service, because
the pause is container-wide, until someone intervenes. That is why the transient list is short and
explicit and unknown exceptions stay bounded.

### Authentication model
Static credentials, stored hashed, checked by one small servlet filter in `common-web` instead of Spring
Security (ADR 0010). Off by default (`chargeflow.auth.enabled`), on in the Azure values.

| Client | Surface | Credential | Roles |
|---|---|---|---|
| Operator, dashboard client | api-dashboard `/api/**`, session-service `/admin/**` | `Authorization: Bearer <token>`; the service holds `SHA-256(token)` | `read` (GET/HEAD/OPTIONS) or `admin` (everything) |
| Roaming partner | ocpi-service `/ocpi/**` (versions too) | `Authorization: Token <base64(token)>` (OCPI 2.2.1) | `read` |
| Charging station | gateway WebSocket handshake `/ocpp/<id>` | HTTP Basic, user = station id, password = a 256-bit random secret (OCPP security profile 1) | – |

Each presented token is hashed and compared in constant time against every configured hash. Station
secrets are issued by `PUT /admin/stations/{id}/credential` (returned once, rotated by a second call),
stored as SHA-256 in `session.station_credential` and published to the Redis hash
`chargeflow:station-secrets`, which the gateway reads on every handshake. `/actuator/**` is open (probes,
Prometheus) and is not routed by the public ingress. TLS terminates at the ingress; inside the cluster
traffic is plain. *Trade-offs:* no per-user identity or audit trail (a token names a client class),
rotation means a new hash and a restart, no TLS client certificates for stations (profiles 2 and 3).

### OCPI slice
ocpi-service implements the CPO side of OCPI 2.2.1, pull only (ADR 0012): `GET /ocpi/versions`,
`/ocpi/2.2.1`, Locations (`/ocpi/cpo/2.2.1/locations[/{id}]`) and CDRs (`/ocpi/cpo/2.2.1/cdrs`) in the
OCPI envelope with `offset`/`limit` (max 100), `date_from`/`date_to`, `X-Total-Count`, `X-Limit` and a
`Link` header. OCPP does not report addresses, so a location is operator data in `ocpi.station_location`;
EVSEs are derived from the connectors in the station's Redis hash with their live status mapped to the
OCPI status enum. CDRs are read from `billing` (and the connector from `session`) inside read-only
transactions, and only for stations with a location row, filtered in SQL so paging stays consistent.
*Trade-offs:* no credentials handshake (partner tokens are configured by the operator), no push (partners
poll), no Sessions/Tariffs/Tokens modules, status changes do not move `last_updated`, and the service
reads two other services' schemas (covered by tests against their real migrations).

### Card spend limits
A card, or all cards of a fleet together, can have a monthly limit (ADR 0011). session-service consumes
`billing.cdr-created`, finds the card through `charging_session`, and in one transaction, under a
Postgres advisory lock on the fleet (or the card), records the CDR id (`cdr_applied`, so a replay counts
once), adds the amount to `card_spend` for the CDR's UTC month and currency, and sets every card of the
group to `LIMIT_REACHED` or back to `ACCEPTED`. After the commit the changed cards are removed from or
added to `chargeflow:cards`, so the gateway rejects them like a blocked card. A reconciler at the top of
every hour in UTC (cron `0 0 * * * *`, and once at startup) clears last month's limits within seconds of
midnight UTC and rebuilds the Redis set; `PUT /admin/cards/{idTag}`
re-evaluates at once. *Trade-off:* limits are soft: they are checked after a session is priced, a running
session is never stopped, and a fleet can overshoot by one session per card charging at the time.

### Anomaly rules beside billing, not inside it
anomaly-service is a second consumer of `session.completed` in its own group, so a slow or failing rule
cannot delay a CDR (ADR 0013). Per session, in one transaction, it records the event id, runs three
fixed rules (implausible average power, the same card at two stations at once, a long session without
energy) against the sessions it has seen, stores at most one finding per session and rule, and
remembers the session. It reports and never blocks: nothing is rejected or held back.

| Rule | Severity | Fires when (default) |
|---|---|---|
| `IMPLAUSIBLE_POWER` | HIGH | average power from start to the end of charging above 350 kW (windows under 10 s ignored) |
| `OVERLAPPING_CARD_USE` | HIGH | the same card at another station in an intersecting interval, looking back 48 h; a Postgres advisory lock per card serializes concurrent arrivals |
| `IDLE_ZERO_ENERGY` | MEDIUM | no energy delivered and the session lasted more than 30 minutes |

An optional explainer (ADR 0014, off by default) can add a short LLM-written text to a finding after the
fact; no rule reads it. *Trade-off:* the rules only see what the event carries (no meter-value series, no
location), and `seen_session` and `anomaly` grow until a retention job exists (`processed_event` is pruned, ADR 0017).

### Read API over the other services' schemas
The API reads Redis and, over read-only connections, the `session`, `billing` and `anomaly` schemas
(ocpi-service does the same for `billing` and `session`). This bends table ownership on
purpose; the integration test builds the tables from the owners' own migrations so schema drift
breaks the build (ADR 0005).

### Virtual threads
Services run on virtual threads (`spring.threads.virtual.enabled`) and the simulator runs one virtual
thread per station. This lets the gateway block on the Kafka acknowledgement inside the WebSocket
handler without tying up platform threads, which keeps the code sequential and readable. The
exception is the Kafka listener threads of session and billing: the classic Kafka consumer pins and
blocks its carrier, which stalled a pod with a 1-CPU limit, so they are platform threads (ADR 0009).

### JSON without a schema registry
JSON keeps the events inspectable with a console consumer. The compatibility rules above are a
convention, enforced by tests rather than a registry; Avro or Protobuf with a registry is the upgrade
path if more teams start consuming the topics.

## What happens when something is down

| Component down | Effect |
|---|---|
| Kafka | Gateway answers CALLs with `InternalError` and stations retry; session and billing consumers pause; billing keeps accumulating outbox rows and publishes them on recovery |
| Redis | Gateway cannot authorize or deduplicate (answers `InternalError`); session-service keeps processing events (live state is skipped and heals later); API station endpoints fail |
| Postgres | session and billing consumers pause and retry until it is back; events wait in Kafka and nothing is dead-lettered (see above); the API fails |
| session-service | Events accumulate in Kafka and are processed when it returns; billing sees nothing new |
| billing-service | `session.completed` accumulates; nothing is lost; CDRs appear after recovery |
| anomaly-service | `session.completed` accumulates in its own group; billing is unaffected; findings appear after recovery |
| ocpi-service | Partners get errors and retry their polling; nothing else is affected (it only reads) |
| A station | Its online flag expires after the TTL; sessions stay `ACTIVE` until a stop arrives |

## Deployment on Kubernetes (kind)

Phase 2 packages every service as a hardened container image (ADR 0006) and deploys them with two
Helm charts (ADR 0009) onto a single-node kind cluster; `scripts/kind-up.ps1 -WithObservability` adds
the observability stack (ADR 0007).

```mermaid
flowchart LR
    subgraph host["Host (Docker Desktop)"]
        ST(["stations / k6"])
        BR(["browser"])
    end
    subgraph kind["kind node chargeflow-control-plane"]
        subgraph ns1["namespace chargeflow"]
            GW["ocpp-gateway<br/>NodePort 30080"]
            SIM["station-simulator"]
            SES["session-service"]
            BIL["billing-service"]
            API["api-dashboard<br/>NodePort 30084"]
            OCPIK["ocpi-service<br/>(port-forward)"]
            ANOK["anomaly-service"]
            K[("kafka<br/>StatefulSet")]
            PG[("postgres<br/>StatefulSet")]
            RD[("redis<br/>StatefulSet, AOF")]
        end
        subgraph ns2["namespace observability"]
            PROM["Prometheus<br/>(kube-prometheus-stack)"]
            AM["Alertmanager"]
            GRAF["Grafana<br/>NodePort 30300"]
            TEMPO["Tempo"]
        end
    end
    ST -- "ws :8080 (host) / :30080 (kind network, k6)" --> GW
    BR -- ":8084" --> API
    BR -- ":3000" --> GRAF
    SIM --> GW
    GW --> K --> SES --> K --> BIL
    GW --- RD
    SES --- PG
    SES --- RD
    BIL --- PG
    API --- PG
    API --- RD
    K --> ANOK --- PG
    OCPIK --- PG
    OCPIK --- RD
    PROM -- "ServiceMonitor<br/>/actuator/prometheus" --> ns1
    PROM -- "SLO rules" --> AM
    ns1 -- "OTLP/HTTP traces" --> TEMPO
    GRAF --> PROM
    GRAF --> TEMPO
```

Host ports are bound to 127.0.0.1 through `deploy/kind/kind-config.yaml`. Each service is one
Deployment with liveness, readiness and startup probes on Actuator, a read-only root filesystem and
uid 10001; Kafka, Postgres and Redis are single-replica StatefulSets from `chargeflow-infra`.

## Deployment on Azure

Phase 3 runs the same chart on AKS against managed backends (ADR 0015), deployed by Argo CD from git
(ADR 0016). Two Terraform roots create it: `deploy/terraform` (foundation and data services) and
`deploy/terraform/addons` (Argo CD, the root Application, the DNS label of the ingress IP). **It has
been applied to Azure four times** (2026-12-02 to 2026-12-05, each time torn down again); what that proved
and what is still unverified is in [azure.md](azure.md).

```mermaid
flowchart TB
    subgraph gh["GitHub"]
        MAIN[("repository, branch main<br/>deploy/azure/image-tag.yaml")]
        GHA["GitHub Actions<br/>images.yml: build, scan, push; promote"]
    end
    subgraph internet["Internet"]
        STA(["stations<br/>wss + Basic"])
        OPS(["operators<br/>Bearer"])
        EMSP(["OCPI partners<br/>Token"])
        LE(["Let's Encrypt<br/>HTTP-01"])
    end
    subgraph azure["Azure subscription, one region"]
        subgraph rg["resource group chargeflow-rg, VNet 10.40.0.0/16"]
            ACR[("ACR Basic")]
            KV[("Key Vault, RBAC<br/>db-password-&lt;role&gt;, redis-key, kafka-jaas,<br/>api-token-sha256, ocpi-token-sha256,<br/>demo-token-sha256")]
            KVDB[("db-admin Key Vault, RBAC<br/>db-password + role copies")]
            subgraph aks["AKS Free tier, 2 x D2s_v5, subnet aks, Azure CNI overlay + Cilium"]
                NGINX["web application routing NGINX<br/>public LB, &lt;label&gt;.&lt;region&gt;.cloudapp.azure.com"]
                subgraph nsargo["ns argocd"]
                    ARGO["Argo CD 3.6<br/>root app -> cert-manager, cluster-issuer, chargeflow"]
                end
                subgraph nscm["ns cert-manager"]
                    CM["cert-manager<br/>ClusterIssuer letsencrypt"]
                end
                subgraph nscf["ns chargeflow, ServiceAccount chargeflow (workload identity)"]
                    GWA["ocpp-gateway"]
                    SESA["session-service"]
                    BILA["billing-service"]
                    APIA["api-dashboard"]
                    OCPIA["ocpi-service"]
                    ANOA["anomaly-service"]
                    CSI["Secrets Store CSI<br/>-> Secret chargeflow-backends"]
                    DBR["db-roles Job<br/>ServiceAccount chargeflow-db-admin"]
                end
            end
            PGF[("PostgreSQL Flexible 16, B1ms<br/>delegated subnet, private DNS")]
            AMR[("Azure Managed Redis Balanced_B0<br/>TLS 10000, private endpoint")]
            EH[("Event Hubs Standard, Kafka 9093<br/>6 event hubs, private endpoint")]
        end
        STATE[("chargeflow-tfstate-rg<br/>Terraform state, Entra ID only")]
    end

    GHA -- "OIDC (federated, main only),<br/>AcrPush" --> ACR
    GHA -- "promote commit" --> MAIN
    ARGO -- "polls" --> MAIN
    ACR -- "AcrPull (kubelet)" --> nscf
    STA --> NGINX
    OPS --> NGINX
    EMSP --> NGINX
    LE --> NGINX
    NGINX -- "/ocpp" --> GWA
    NGINX -- "/api; / /index.html /app.js /style.css (Exact)" --> APIA
    NGINX -- "/ocpi" --> OCPIA
    NGINX -- "/admin" --> SESA
    CM -- "certificate chargeflow-tls" --> NGINX
    KV -- "Key Vault Secrets User" --> CSI
    KVDB -- "Secrets User, db-admin identity only" --> DBR
    GWA & SESA & BILA & ANOA -- "SASL_SSL" --> EH
    SESA & BILA & APIA & OCPIA & ANOA -- "TLS" --> PGF
    DBR -- "TLS, administrator" --> PGF
    GWA & SESA & APIA & OCPIA -- "TLS" --> AMR
```

- **Public surface:** one host, two Ingress objects: `/ocpp` (WebSocket, 3600 s proxy timeouts) and
  `/api`, `/ocpi`, `/admin`, plus the dashboard files `/`, `/index.html`, `/app.js`, `/style.css` as
  `Exact` routes to api-dashboard, open without a token; the page asks for one
  ([ADR 0018](adr/0018-azure-dashboard-access.md)). Swagger UI is not routed: use
  `kubectl port-forward svc/api-dashboard`. No catch-all (`/` is `Exact` only), so
  `/actuator`, Grafana and Argo CD are not reachable from outside. Port 80 is open for HTTP-01.
- **Private data plane:** Postgres is VNet-integrated, Managed Redis and Event Hubs have private
  endpoints; none has a public endpoint (`scripts/terraform-policy-check.ps1` enforces it). The API
  server and Key Vault keep public endpoints with Entra RBAC (and an optional IP allow-list for the API
  server).
- **Secrets:** Terraform writes one `db-password-<role>` per database service, `redis-key` and `kafka-jaas`;
  the operator writes the three token hashes (operator, OCPI partner, read-only demo) and, for the in-cluster
  demo simulator, the `simulator-seed` (ADR 0019). The CSI driver syncs all of them (ten, eleven with the
  seed) into `chargeflow-backends` using the workload identity federated to `chargeflow/chargeflow`. The
  Postgres administrator's `db-password` is in a second vault with a copy of the role passwords. Only the
  `db-roles` Job reads it, as its own identity federated to `chargeflow/chargeflow-db-admin`, through a
  SecretProviderClass that syncs no Secret (ADR 0022). No secret is in git, values files or Terraform outputs (the
  Terraform state does contain the generated values and lives in an Entra-only storage account).
- **Database access:** each database service logs in as its own Postgres role, which owns only its
  schema; ocpi-service and the dashboard get read access to the schemas they read (ADR 0021). Every JDBC
  connection checks the server certificate (`verify-full`). Every pod still shares one workload identity,
  so code inside any pod could read every Key Vault secret (ADR 0021, Consequences).
- **Pod network:** NetworkPolicies (ADR 0020) deny all ingress to the ChargeFlow pods except NGINX to
  the four Ingress backends and station-simulator to ocpp-gateway; kubelet probes come from the node.
  Egress is not restricted.
- **Delivery:** a push to `main` builds and scans each image, pushes it to GHCR and (with OIDC, no
  stored secret) to ACR, and the `promote` job commits the SHA to `deploy/azure/image-tag.yaml`; Argo CD
  syncs it. CI holds no cluster credentials; rollback is a `git revert`.
- **Demo stations:** real stations connect through `/ocpp`; for demos an optional in-cluster station
  simulator (`simulator.enabled`, ADR 0019) runs `CF-001`..`CF-003` against the gateway with station
  secrets derived from `simulator-seed`, and `scripts/azure-demo-traffic.ps1` is the laptop alternative
  (local Docker against the public `/ocpp`; it rotates those stations' secrets, so only with the simulator off).
- **Not on Azure:** the observability stack of kind and
  the in-cluster Kafka, Postgres and Redis (replaced by the managed services; the in-cluster Kafka is the
  documented fallback if Event Hubs fails the smoke test).

## Service level objective

**SLO:** 99 % of station events are applied by session-service within 2 s of the gateway receiving
them, over a rolling 28 days.

- **SLI:** session-service records the timer `chargeflow.session.event.latency` (Prometheus
  `chargeflow_session_event_latency_seconds_*`, label `application`) from the event's `receivedAt`
  (gateway clock) to the moment it is applied. The recording rules
  `chargeflow:session_event_latency:good_ratio_5m`, `_1h` and `_28d` are the share of events in the
  `le="2.0"` bucket (`deploy/helm/chargeflow/files/slo-rules.yaml`, unit-tested with promtool).
- **Alert:** `EventLatencySLOFastBurn` (severity `page`) fires when the 5 m and the 1 h error ratio
  both exceed 14.4 x the 1 % budget for 2 minutes.
- **Measured** ([performance.md](performance.md), k6 on kind, decimals truncated): SLI 1 at 100
  stations. At 300 stations it was at the edge: 0.9952, 0.8688 and 1 in three runs. At 600 stations
  it was 0.0908.
  - At 600, saturation of session-service's three serial Kafka listener threads is proven. Each
    thread spends 4.70 to 6.16 ms per event, mostly in a database transaction; CPU was not the
    limit.
  - At 300, measured demand used roughly 62 to 73 % of that bound. One run was tipped by a transient
    stall that was not diagnosed.
  - A rerun on the Phase 3 build with listener concurrency 6 raised the SLI at 600 stations from
    0.0928 to 0.5134 and at 300 stations from 0.9310 to 1, with the per-event time hardly
    changing. The evidence points to the thread count, not Postgres commit latency (one run per
    cell, so evidence, not proof). 600 stations still fails the SLO at 6 threads, and 6 is the
    most `ocpp.station-events` allows (6 partitions). session-service now defaults to 6; Azure is
    pinned to 3 ([ADR 0017](adr/0017-transaction-counter-and-retention.md)).

## Known limits

- **Azure is proven only as far as four short-lived applies went** (2026-12-02 to 2026-12-05,
  [azure.md](azure.md), the four Results sections): the stack deployed, Event Hubs carried the full pipeline (transactional producers,
  consumer groups), the private DNS zones resolved, Flyway needed no extra GRANT, and the smoke test
  passed with a staging certificate. A second apply ran the browser dashboard through the ingress with
  the demo token, a production Let's Encrypt certificate, the demo traffic script and smoke checks 18 and
  19 (all worked). A third ran the in-cluster simulator beside the smoke test, and a fourth was driven
  end to end by `scripts/azure-deploy.ps1`, including a clean teardown. Still unverified: Event Hubs with `pause()`/resume and over a long run, the Postgres
  connection budget, the staging-certificate fallback, and Let's Encrypt rate limits across many repeated
  deployments.
- Authentication is static tokens and per-station secrets (ADR 0010): no per-user identity or audit
  trail, rotation needs a new hash and a restart, no OCPP security profiles 2/3. Grafana on kind is
  anonymous read-only on 127.0.0.1. On Azure the dashboard page is public and asks for a token, which
  it keeps in page JavaScript (`sessionStorage`), so cross-site scripting would expose it; the mitigations
  are `textContent`-only rendering and a `default-src 'self'; frame-ancestors 'none'` CSP ([ADR 0018](adr/0018-azure-dashboard-access.md)).
- **Spend limits are soft** (ADR 0011): checked after billing priced a finished session, a running session
  is never stopped, a fleet can overshoot by one session per card charging at the time, and the Redis card
  set can lag a commit until the next hourly reconcile.
- **Anomaly rules have blind spots** (ADR 0013): only session averages (no meter-value series), one
  threshold for all stations, overlap only found after the second session completed and within the
  48 h lookback, shared fleet cards look like clones. Findings are a list nobody is alerted about.
- `GET /api/anomalies` answers 500 until anomaly-service has run its Flyway migration (api-dashboard reads the
  `anomaly` schema read-only).
- **The dev seed migration resets operator card status:** `R__dev_seed_cards.sql` upserts with
  `ON CONFLICT DO UPDATE SET status = EXCLUDED.status` and Azure runs the dev profile, so any later edit of
  that file resets an operator BLOCK or LIMIT_REACHED on `CARD-001..003`.
- **Card and station-credential sync use a fixed `:sync` temp key** (`CardSync.publish()`,
  `StationCredentialSync.run()`) guarded by JVM-local synchronization only, so with more than one replica two
  pods starting at once could clobber each other's temp key. Replicas are 1 everywhere today.
- **Partial retention** (ADR 0017): `processed_event` (session, anomaly; 14 days) and published `outbox`
  rows (billing; 7 days) are pruned hourly. Retention of `cdr_applied`, `card_spend`, `seen_session` and
  `anomaly` still does not exist, so those tables only grow. Each job deletes at most `max-batches-per-run`
  (100) batches of 5,000, so 500,000 rows per run: an old backlog drains over several hourly runs, and a
  long run cannot starve the outbox relay (billing) or the counter seeder (session).
- **OCPI is a pull-only CPO slice** (ADR 0012): no credentials registration, no push, no Sessions,
  Tariffs or Tokens modules; locations are operator data and stations without one are not published.
- **Demo seed data is on everywhere**, Azure included (`springProfiles: dev`: cards `CARD-001..003`,
  tariffs, Berlin locations for `CF-001..003`). There is no production profile without seed data yet.
- **The simulator needs one card per station** to stay anomaly-free: each station uses
  `id-tags[stationIndex % id-tags.size()]`, so with more stations than cards cards are shared and
  `OVERLAPPING_CARD_USE` fires (the simulator warns). The k6 load test uses one card for every station
  and therefore scales anomaly-service to 0.
- Alert `severity: page` has no Alertmanager receiver configured (the null receiver), so alerts
  fire but nobody is paged; on Azure there is no Prometheus stack or Azure Monitor alerting at all.
- **Transaction ids come from a Redis counter, seeded with headroom** (ADR 0017). session-service raises the
  counter to `max(transaction_id)` in Postgres plus a headroom (100000) at startup and every minute, and the
  gateway refuses StartTransaction (`InternalError`) while the key is missing, so a lost key cannot restart ids
  at 1. After a Redis loss the counter restarts 100000 above the stored maximum, which covers ids issued but
  not yet stored as long as the Kafka backlog holds fewer than the headroom in StartTransaction events. Residuals:
  a backlog bigger than the headroom, the up to 60 s before the next seed after a partial rollback (key present
  but lower, as a Managed Redis failover can cause, ADR 0015), and on a new environment the gateway cannot issue
  ids until session-service has started once. Ids jump by the headroom after a loss (OCPP int32 leaves room for
  about 21,000 such incidents). The seed's `max(transaction_id)` is a sequential
  scan, because `charging_session.transaction_id` has no index; that is fine at current volumes and
  should get an index if the table reaches tens of millions of rows.
- **Single region, no zone redundancy** on Azure: one AKS system pool of two nodes (Free tier, no SLA),
  Postgres without HA or geo-redundant backup, one replica per service; no backup restore has been
  drilled.
- Single node, single replica on kind: one Kafka broker, one Postgres, one Redis and one pod per service
  on a one-node kind cluster; the infra chart has no backups, TLS or authentication and Kafka runs with
  replication factor 1 (ADR 0009). The gateway keeps each station's WebSocket in memory
  (`ConnectionRegistry`), so more gateway replicas spread stations but do not share them.
- Event throughput is bounded by session-service's serial listener threads
  (`spring.kafka.listener.concurrency`, default 6 with a Hikari pool of 16 on kind; Azure pins 3 with a pool of 3)
  times the per-event cost, which is mostly one database transaction.
  - On the test machine, 3 threads were saturated at 600 stations and 6 threads (one per partition, the
    most the topic allows) reached an SLI of 0.5134, still failing the SLO. At 300 stations with 3 threads
    two of four runs across Phase 2 and the rerun failed ([performance.md](performance.md)).
  - The evidence points to the thread count rather than Postgres commit latency; one run per cell, and no
    WAL or fsync metrics were collected. More than 6 threads needs more partitions.
  - Raising concurrency on Azure needs a review of `postgres_sku_name` and the pool first (ADR 0017).
  - These numbers are for one machine, not a production sizing.
