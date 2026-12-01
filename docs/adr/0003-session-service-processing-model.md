# ADR 0003: Session service processing model

- Status: Accepted; item 5 superseded by ADR 0008
- Date: 2026-11-30

## Context

session-service turns the stream of station events into charging sessions (Postgres), keeps live
station state (Redis) and announces finished sessions (`session.completed`). Kafka delivers
at-least-once, events can be redelivered, and a station's messages can arrive in an unhelpful order
(for example a stop that is processed before its start, or a duplicate after a reconnect).

## Decisions

1. **Plain JDBC (`JdbcClient`) instead of JPA.** The work is a few explicit statements
   (`SELECT ... FOR UPDATE`, insert, update, `INSERT ... ON CONFLICT DO NOTHING`). Writing the SQL
   keeps the idempotency and locking behaviour visible. Flyway owns the schema; the connection uses
   `currentSchema=session`.
2. **Idempotency by event id, in the same transaction.** `processed_event(event_id)` is written in
   the transaction that applies the event. A conflict means "already processed" and the event is
   skipped; a rollback removes the marker together with the effects. The session row additionally
   has the natural key `UNIQUE (station_id, transaction_id)`.
3. **The state machine is pure code.** `SessionLifecycle` maps (existing session, event) to a
   `Transition` (created / updated / completed / ignored) with no I/O, so every ordering case is a
   unit test.
4. **Out-of-order handling.** A stop without a known start creates an `INCOMPLETE` row (start fields
   null); when the start arrives later the row becomes `COMPLETED` and the session is announced.
   MeterValues for an unknown or finished transaction, stale readings (lower than already recorded)
   and repeated starts/stops are ignored with a warning and a metric. Only self-contradicting data
   (`meterStop < meterStart`) is treated as poison.
5. **Dead-letter topic.** Failures are retried with exponential backoff (about 30 s in total); an
   unparsable record or a `PoisonEventException` goes to `ocpp.station-events.dlt` immediately. The
   dead letter keeps the original key and value plus the exception in headers, and the partition is
   left to the producer because the DLT has one partition. Dead-lettered events are not replayed
   automatically. *Superseded in part by ADR 0008: outages now pause the container and never
   dead-letter; bounded failures are still retried and then dead-lettered.*
6. **Publishing `session.completed` without an outbox.** The send (and wait for the broker ack)
   happens inside the database transaction, before commit. If the publish fails, the transaction
   rolls back and the event is retried. If the process dies after the publish but before the commit,
   the retry publishes the same `SessionCompleted` again; its `eventId` is derived from the session
   id, and billing deduplicates on `session_id`. This gives at-least-once delivery with far less
   machinery than an outbox. The cost is that a slow broker holds a database transaction open for up
   to the send timeout (5 s). Billing uses a real outbox (M4) because it writes its own business
   record and must publish about it.
7. **Redis is a cache, updated after commit.** The station hash and the online flag are derived
   views. A Redis failure is logged and does not fail the event; the next event heals the state.
   Duplicates and replays do not touch Redis, so an old redelivery cannot move state backwards.
8. **Online flag.** `chargeflow:station:{id}:online` has a TTL (`chargeflow.session.online-ttl`,
   default 3 minutes, i.e. three missed 60 s heartbeats) and is refreshed by every message from the
   station, not only by heartbeats, because any message proves the connection is alive. The hash
   with the last known state outlives the flag.
9. **Idle time for billing.** The session tracks `last_energy_at`, the time of the latest reading at
   which energy increased (a stop reading above the last meter reading counts as energy until the
   stop). `SessionCompleted.chargingEndedAt` carries it; billing charges `stoppedAt − chargingEndedAt`
   as idle time (see ADR 0004).
10. **`auth_card` is the source of truth for cards.** At startup, accepted cards are copied into the
   Redis set the gateway reads (swapped atomically; an empty table leaves Redis alone). Dev seed data
   lives in a repeatable migration under `db/dev`, active only with the `dev` profile.

## Consequences

- Positive: replays and reordering are covered by integration tests; no state can be half-applied.
- Negative: `processed_event` grows without bound; a retention job (delete rows older than the topic
  retention) is needed before a long-running deployment.
- Negative: transaction ids restart if the gateway's Redis counter is lost, which would collide with
  existing `(station_id, transaction_id)` rows. A persistent counter (or a Postgres sequence) is the
  fix when this becomes real.
