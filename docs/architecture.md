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
    BIL -- "billing.cdr-created<br/>via outbox" --> OUT(("consumers<br/>(none yet)"))

    GW <-. "cards, tx ids,<br/>dedupe" .-> R[("Redis")]
    SES -- "live station state<br/>online flag (TTL)" --> R
    SES -- "sessions<br/>processed_event" --> PGS[("Postgres<br/>schema session")]
    BIL -- "tariffs, CDRs,<br/>outbox" --> PGB[("Postgres<br/>schema billing")]

    API["api-dashboard<br/>REST + static UI"] -- "read" --> R
    API -- "read-only" --> PGS
    API -- "read-only" --> PGB
    USER(["browser"]) --> API

    GW -. "failed records" .-> DLT1[["ocpp.station-events.dlt"]]
    SES -. "failed records" .-> DLT1
    BIL -. "failed records" .-> DLT2[["session.completed.dlt"]]
```

| Service | Responsibility | Owns |
|---|---|---|
| `station-simulator` | Fake stations: boot, authorize, charge, stop; optional failure injection | – |
| `ocpp-gateway` | WebSocket server; validates OCPP frames, answers stations, publishes normalized events | Redis: cards (read), transaction counter, reply dedupe |
| `session-service` | Builds sessions from events, keeps live station state, announces finished sessions | Postgres `session.*`, Redis station state |
| `billing-service` | Prices finished sessions into CDRs, announces them through a transactional outbox | Postgres `billing.*` |
| `api-dashboard` | Read-only REST API, OpenAPI docs, static dashboard | nothing (reads the others) |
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
| `session.completed` | sessionId | `SessionCompleted` | 6 | session-service → billing-service (group `billing-service`) |
| `billing.cdr-created` | sessionId | `ChargeDetailRecord` | 6 | billing-service → (no consumer yet) |
| `ocpp.station-events.dlt` | original key | original record + exception headers | 1 | session-service error handler |
| `session.completed.dlt` | original key | original record + exception headers | 1 | billing-service error handler |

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
| `session.auth_card` | Source of truth for RFID cards (synced to Redis at startup) |
| `billing.tariff` | Immutable, versioned price lists (`valid_from`) |
| `billing.charge_detail_record` | One row per session, `UNIQUE (session_id)`; stores the price breakdown and tariff version |
| `billing.outbox` | Announcements waiting to be relayed to Kafka |

**Redis** (key layout in `dev.chargeflow.common.RedisKeys`):

| Key | Content |
|---|---|
| `chargeflow:cards` | Set of accepted RFID tags |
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
| A station | Its online flag expires after the TTL; sessions stay `ACTIVE` until a stop arrives |

## Known limits and where Phase 2 picks up

- No authentication or authorization anywhere (stations are identified by URL path only).
- `processed_event` and published `outbox` rows have no retention job.
- Transaction ids come from a Redis counter; losing it would collide with stored sessions.
- No metrics pipeline yet: services expose Micrometer metrics through Actuator, ready for
  Prometheus, Grafana and tracing in Phase 2, as are health probes for Kubernetes.
- Single-node infrastructure in Docker Compose; no deployment descriptors yet.
