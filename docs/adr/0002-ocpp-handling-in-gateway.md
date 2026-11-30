# ADR 0002: Hand-written OCPP handling, shared model, at-least-once publishing

- Status: Accepted
- Date: 2026-11-30

## Context

The gateway must speak a small subset of OCPP 1.6J, and the simulator must speak the same subset from
the other side. We want the protocol to be understood, not hidden behind a library, and we need
stations that reconnect or re-send messages to be handled safely.

## Decisions

1. **No OCPP library.** Frames (`[2|3|4, ...]`), validation and the seven supported actions are
   implemented by hand on top of Spring's plain `WebSocketHandler` and Jackson. The subset is small
   enough that this is less code than configuring a library.
2. **The wire model lives in `common`** (`dev.chargeflow.common.ocpp`): frame types, codec, payload
   records with `validate()`. The gateway and the simulator both use it, so they cannot drift apart,
   and the simulator doubles as a conformance check for the gateway. No new dependencies.
3. **Protocol errors never close the connection.** Malformed frames and invalid payloads get a
   CALLERROR (`-1` as id when the id is unreadable); the connection stays open.
4. **Idempotency by reply replay.** After handling a CALL the gateway stores the reply in Redis for
   10 minutes under `stationId + uniqueId`, together with a SHA-256 fingerprint of action and
   payload. A re-sent CALL (same fingerprint) gets the stored reply and nothing is published again.
   A *different* message that only reuses an old unique id is processed normally. This matters:
   real stations restart their message counters when they reboot, and the first version of this
   rule (keyed on ids alone) made the gateway and downstream consumers silently drop genuine
   messages. It was found by running the simulator twice against the same stack.
5. **At-least-once publishing.** The gateway publishes to Kafka and waits for the ack (`acks=all`,
   idempotent producer) *before* replying and storing the reply. If the gateway dies between publish
   and store, the station retries and the event is published again. To make that harmless, the
   `eventId` is derived deterministically from `stationId + uniqueId + fingerprint`, so consumers
   can drop the duplicate by `eventId`. One known gap: a retried `StartTransaction` in that crash window would
   allocate a second transaction id; session-service must also guard on natural keys.
6. **Events are JSON strings** on Kafka (`StringSerializer`), written and read with the shared
   `ChargeFlowJson` mapper and polymorphic `type` field, rather than Spring's JSON serializer with
   type headers. Consumers do not depend on Java class names in headers.
7. **Station authentication (Phase 1)** is the station id in the URL path, validated against a
   configurable regex (`chargeflow.gateway.station-id-pattern`), plus the required `ocpp1.6`
   subprotocol. This stands in for a real station registry; Basic Auth is a later addition.
8. **Cards** are a Redis set (`chargeflow:cards`), seeded from `chargeflow.gateway.seed-cards`
   (dev profile). The brief allows Postgres or Redis; Redis keeps the gateway free of a database
   until session-service owns the `auth_card` table in M3.
9. **Transaction ids** come from a Redis `INCR`, unique across stations and gateway replicas.
10. **Unknown card on StartTransaction** gets an `Invalid` idTagInfo (with a transaction id, as OCPP
    requires) but publishes no event, since no session should exist for it.

## Consequences

- Positive: small, readable protocol code with unit tests per concern; the gateway runs without a
  database; duplicates and reconnects are covered by integration tests.
- Negative: only the documented subset is supported (statuses SuspendedEV/SuspendedEVSE/Reserved are
  rejected with PropertyConstraintViolation; `MeterValues` requires an energy register sample).
- Negative: the 10-minute dedupe window means a re-send after that is processed as new. The
  downstream `eventId` check is the second line of defence.
