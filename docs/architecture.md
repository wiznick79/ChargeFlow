# ChargeFlow architecture

ChargeFlow is an event-driven backend for an EV charging network. Stations speak a subset of the public
OCPP 1.6J protocol over WebSocket; everything after the gateway is Kafka events, Postgres and Redis.
This document explains how the pieces fit and why they are built the way they are. Individual decisions
are recorded in [docs/adr](adr).

## System overview

```mermaid
flowchart LR
    SIM["station-simulator<br/>virtual stations"] -- "OCPP 1.6J<br/>WebSocket" --> GW["ocpp-gateway"]
    GW -- "ocpp.station-events<br/>key: stationId" --> SES["session-service"]
    SES -- "session.completed<br/>key: sessionId" --> BIL["billing-service"]
    SES -- "session.completed" --> ANO["anomaly-service"]
    ANO -- "findings,<br/>seen sessions" --> PGA[("Postgres<br/>schema anomaly")]
    BIL -- "billing.cdr-created<br/>via outbox" --> SES

    GW <-. "cards, tx ids,<br/>dedupe" .-> R[("Redis")]
    SES -- "live station state<br/>online flag (TTL)" --> R
    SES -- "sessions<br/>processed_event" --> PGS[("Postgres<br/>schema session")]
    BIL -- "tariffs, CDRs,<br/>outbox" --> PGB[("Postgres<br/>schema billing")]

    API["api-dashboard<br/>REST + static UI"] -- "read" --> R
    API -- "read-only" --> PGS
    API -- "read-only" --> PGB
    API -- "read-only" --> PGA
    USER(["browser"]) --> API

    GW -. "failed records" .-> DLT1[["ocpp.station-events.dlt"]]
    SES -. "failed records" .-> DLT1
    BIL -. "failed records" .-> DLT2[["session.completed.dlt"]]
    ANO -. "failed records" .-> DLT2
    SES -. "failed CDRs" .-> DLT3[["billing.cdr-created.dlt"]]
```

| Service | Responsibility | Owns |
|---|---|---|
| `station-simulator` | Fake stations: boot, authorize, charge, stop; optional failure injection | – |
| `ocpp-gateway` | WebSocket server; validates OCPP frames, answers stations, publishes normalized events | Redis: cards (read), transaction counter, reply dedupe |
| `session-service` | Builds sessions from events, keeps live station state, announces finished sessions; owns cards, fleets and monthly spend limits | Postgres `session.*`, Redis station state and card set |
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
| `session.processed_event` | Idempotency ledger of consumed event ids |
| `session.auth_card` | Source of truth for RFID cards: status (`ACCEPTED`, `BLOCKED`, `LIMIT_REACHED`), owner, fleet, monthly limit; eligible cards are synced to Redis |
| `session.fleet` | Fleets of cards with a shared monthly limit |
| `session.card_spend` | Spend per card, UTC calendar month and currency |
| `session.cdr_applied` | Idempotency ledger of counted CDR ids |
| `anomaly.seen_session` | Sessions the anomaly rules have evaluated (the overlap rule reads it); not pruned yet |
| `anomaly.anomaly` | One finding per session and rule, `UNIQUE (session_id, rule)`; `detail` is JSONB |
| `anomaly.processed_event` | Idempotency ledger of consumed event ids |
| `billing.tariff` | Immutable, versioned price lists (`valid_from`) |
| `billing.charge_detail_record` | One row per session, `UNIQUE (session_id)`; stores the price breakdown and tariff version |
| `billing.outbox` | Announcements waiting to be relayed to Kafka |

**Redis** (key layout in `dev.chargeflow.common.RedisKeys`):

| Key | Content |
|---|---|
| `chargeflow:cards` | Set of accepted RFID tags (neither blocked nor over a spend limit) |
| `chargeflow:transaction-id` | Counter for network-wide transaction ids |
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

### Card spend limits
A card, or all cards of a fleet together, can have a monthly limit (ADR 0011). session-service consumes
`billing.cdr-created`, finds the card through `charging_session`, and in one transaction, under a
Postgres advisory lock on the fleet (or the card), records the CDR id (`cdr_applied`, so a replay counts
once), adds the amount to `card_spend` for the CDR's UTC month and currency, and sets every card of the
group to `LIMIT_REACHED` or back to `ACCEPTED`. After the commit the changed cards are removed from or
added to `chargeflow:cards`, so the gateway rejects them like a blocked card. An hourly reconciler (also
at startup) clears last month's limits and rebuilds the Redis set; `PUT /admin/cards/{idTag}`
re-evaluates at once. *Trade-off:* limits are soft: they are checked after a session is priced, a running
session is never stopped, and a fleet can overshoot by one session per card charging at the time.

### Anomaly rules beside billing, not inside it
anomaly-service is a second consumer of `session.completed` in its own group, so a slow or failing rule
cannot delay a CDR (ADR 0013). Per session, in one transaction, it records the event id, runs three
fixed rules (implausible average power, the same card at two stations at once, a long session without
energy) against the sessions it has seen, stores at most one finding per session and rule, and
remembers the session. It reports and never blocks: nothing is rejected or held back. *Trade-off:* the
rules only see what the event carries (no meter-value series, no location), and `seen_session` grows
until a retention job exists.

### Read API over the other services' schemas
The API reads Redis and, over read-only connections, the two schemas. This bends table ownership on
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
    PROM -- "ServiceMonitor<br/>/actuator/prometheus" --> ns1
    PROM -- "SLO rules" --> AM
    ns1 -- "OTLP/HTTP traces" --> TEMPO
    GRAF --> PROM
    GRAF --> TEMPO
```

Host ports are bound to 127.0.0.1 through `deploy/kind/kind-config.yaml`. Each service is one
Deployment with liveness, readiness and startup probes on Actuator, a read-only root filesystem and
uid 10001; Kafka, Postgres and Redis are single-replica StatefulSets from `chargeflow-infra`.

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
  - Postgres commit latency and listener concurrency are equal suspects for the per-event cost.

## Known limits

- No authentication or authorization anywhere (stations are identified by URL path only; Grafana is
  anonymous read-only on 127.0.0.1).
- Alert `severity: page` has no Alertmanager receiver configured (the null receiver), so alerts
  fire but nobody is paged.
- `processed_event` and published `outbox` rows have no retention job.
- Transaction ids come from a Redis counter. Redis runs with AOF in `chargeflow-infra`, which makes
  losing it unlikely, not impossible; losing it would collide with stored sessions.
- Single node, single replica: one Kafka broker, one Postgres, one Redis and one pod per service on a
  one-node kind cluster; the infra chart has no backups, TLS or authentication and Kafka runs with
  replication factor 1 (ADR 0009). The gateway keeps each station's WebSocket in memory
  (`ConnectionRegistry`), so more gateway replicas spread stations but do not share them.
- Event throughput is bounded by session-service's three serial listener threads
  (`spring.kafka.listener.concurrency: 3`) times the per-event cost, which is mostly one database
  transaction.
  - On the test machine that bound was saturated at 600 stations. At 300 stations one of three runs
    broke after an undiagnosed stall ([performance.md](performance.md)).
  - Whether concurrency or Postgres commit latency dominates is not yet separated. The next step is
    a run with concurrency 6, or with Postgres WAL and commit timings.
  - These numbers are for one machine, not a production sizing.
