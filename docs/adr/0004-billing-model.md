# ADR 0004: Billing model, money handling and the outbox

- Status: Accepted
- Date: 2026-11-30

## Context

billing-service turns every `session.completed` event into one priced charge detail record (CDR) and
announces it on `billing.cdr-created`. Sessions can be redelivered or replayed, and money must never
be billed twice, rounded inconsistently, or lost between the database and Kafka.

## Decisions

1. **Money is `BigDecimal` / `NUMERIC` with an explicit scale and rounding.** Amounts have scale 2
   and `RoundingMode.HALF_UP` (commercial rounding). Rates have 4 decimals in the database. No
   `double` anywhere in the money path. The currency is stored with every CDR.
2. **Pricing rules** (pure code, `Pricer`):
   - energy: `energyWh / 1000 × price_per_kwh`, computed exactly, rounded once;
   - start fee: flat, once per session;
   - idle fee: `idle_fee_per_min ×` *full* idle minutes (partial minutes are free);
   - each line is rounded on its own and the total is their sum, so the lines on a CDR always add up
     (the database enforces `amount = energy_amount + start_fee + idle_fee`);
   - a session that delivered 0 Wh costs 0.00 (no start or idle fee) but still gets a CDR.
3. **Idle time needs a "charging ended" time.** OCPP has no event for "the car is full"; the best
   signal is the last meter reading at which energy still increased. session-service now records it
   (`last_energy_at`) and `SessionCompleted` carries it as `chargingEndedAt`. Idle time is
   `stoppedAt − chargingEndedAt`. When the station sent no meter values it is unknown and no idle fee
   is charged. The field is additive and optional, so the event version stays 1.
4. **Versioned tariffs.** Tariffs are immutable rows with a unique `version` and a `valid_from`. A
   session is priced with the tariff in force when it *started* (latest `valid_from` not after the
   start), and the CDR stores that `tariff_version`. A price change is a new row, never an update.
5. **Idempotency is a database constraint.** `charge_detail_record.session_id` is `UNIQUE` and the
   insert is `ON CONFLICT DO NOTHING`; a replay inserts nothing and publishes nothing. The CDR id is
   derived from the session id, so even the announcement is identical on a replay.
6. **Transactional outbox.** The CDR row and an `outbox` row are written in one transaction. A relay
   (`OutboxRelay`, polling every 500 ms) publishes the oldest unpublished row, waits for the broker
   ack, marks it published, and commits, one transaction per row. `FOR UPDATE SKIP LOCKED` lets
   several billing instances relay safely. If Kafka is down rows simply stay pending and are retried;
   if the process dies between the ack and the commit the row is sent again. Delivery to Kafka is
   therefore at-least-once, and consumers deduplicate on the CDR `id`. This is the reason billing
   uses an outbox while session-service (ADR 0003) does not: billing creates a durable financial
   record and the announcement must never be lost or disagree with it.
7. **Unbillable sessions are dead-lettered.** A session that started before any tariff existed, or
   with contradictory data (stopped before it started, negative energy), goes to
   `session.completed.dlt` immediately. After an operator adds the missing tariff, the record can be
   replayed from the DLT; the unique constraint makes a replay safe.

## Consequences

- Positive: exactly-once effect on the CDR table; no lost announcements; every amount is explainable
  from the stored breakdown and tariff version.
- Negative: the outbox adds up to one poll interval of latency and a polling load of one cheap query
  per interval. Published rows accumulate and need a retention job.
- Negative: no tariff dimensions beyond the three fees (no time-of-day pricing, no per-card
  tariffs, no tax). Currency conversion is out of scope.
- Negative: replaying from the DLT is a manual step in Phase 1.
