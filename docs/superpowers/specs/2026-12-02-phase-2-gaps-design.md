# Closing the Phase 2/3 gaps: design

Status: awaiting approval. Date: 2026-12-02.

## Intent

Three known gaps are documented but unfixed: the Redis transaction-id counter can hand out an id a stored
session already has, `processed_event` and published `outbox` rows grow without limit, and the load-test
bottleneck is unresolved (and measured before Phase 3). They are cheap to close, and closing them makes the
first Azure apply less risky (Managed Redis persistence is weaker than the kind AOF).

## Goals

- After any Redis loss or rollback, the gateway never issues a transaction id that already exists in Postgres
  (beyond a bounded window, below).
- Dedupe and outbox tables stop growing, without weakening idempotency.
- Decide, with a measurement, whether session-service throughput is limited by listener concurrency or by
  Postgres commit latency, and publish current numbers.

## Non-goals

- Retention for `cdr_applied`, `card_spend`, `seen_session`, `anomaly` (business data or dedupe keys; stay
  documented as growing).
- Moving id allocation into Postgres (gateway stays DB-free).
- Any Azure change; the first real apply is still human-run.

## Approaches (counter)

- **A. Seed from the database. Chosen by the user.** session-service raises the Redis counter to
  `max(counter, max(transaction_id) in Postgres)`; the gateway refuses to issue ids while the key is missing.
- B. Gateway allocates from a Postgres sequence. Airtight, but gives the gateway a database and a synchronous
  call per start. Rejected: large change for a small risk.

## Design

### 1. Counter (approach A)

- `common` gets the Lua script constant and key (`RedisKeys.TRANSACTION_ID` already exists).
- session-service: `TransactionCounterSeeder` runs once at startup and then every minute
  (`chargeflow.session.counter-seed-interval`, default 60 s). It reads `SELECT max(transaction_id)` (0 if the
  table is empty) and runs an atomic Lua script: set the key to the value only if the key is missing or lower.
  Never lowers the counter. A Redis or DB failure is logged and retried on the next tick; it never stops the
  service.
- Gateway: `RedisTransactionIdGenerator.next()` uses a Lua script that increments only if the key exists and
  otherwise returns "missing". On missing it throws `TransactionIdUnavailableException`; `OcppRequestHandler`
  answers the StartTransaction with an OCPP CALLERROR `InternalError` and counts it in a metric
  (`chargeflow_gateway_transaction_id_unavailable_total`). The station retries (the simulator already tolerates
  CALLERRORs; verify in a test).
- Cost, documented in an ADR (0017): on a brand-new environment the gateway cannot issue ids until
  session-service has started once. After a partial rollback (key present but lower) ids can repeat for at
  most one seed interval. The `(station_id, transaction_id)` natural key limits the damage, and the Azure
  runbook's acceptance item becomes "bounded to one minute" instead of "unbounded".

### 2. Retention

- One `RetentionJob` per service (session, anomaly: `processed_event`; billing: published `outbox`), scheduled
  hourly, deleting in batches (default 5,000 rows per statement, looped until a batch is short) so no long
  lock or transaction.
- Defaults: `processed_event` 14 days (above Event Hubs' 7-day retention, so any redelivered event is still
  deduplicated); published `outbox` 7 days. Unpublished outbox rows are never deleted. Both configurable;
  `0` disables.
- Metrics: rows deleted per run (counter) and job failures. Failure is logged and retried next hour.
- The Flyway migrations add an index on `processed_event(processed_at)` if none exists.

### 3. Load test

- Rerun the existing k6 scenarios on kind with the current main, at the steps used before (100, 300, 600
  stations), then repeat 300 and 600 with listener concurrency 6 (one thread per partition).
- Reading the result: if throughput and SLI improve with 6, the cause was concurrency and the default changes
  (session-service CPU limit and Hikari pool checked first: pool cap is 3 on Azure, so a change to 6 needs a
  matching pool and `postgres_sku_name` review, recorded in the ADR). If not, the cause is commit latency and
  the doc says so without a config change.
- `docs/performance.md` gets the new numbers, the pre-Phase-3 caveat is removed, and the bottleneck section is
  rewritten from the evidence. Numbers are recorded only if the run completes; failures are reported as such.

## What is left to the builder

Class and test names, exact SQL, metric label details, the Lua script text, and the load-test harness
invocation (existing scripts under `scripts/` and `load/`).

## Risks

- e2e and kind smoke tests start the gateway before session-service has seeded: tests must start (or wait for)
  session-service, or seed the key.
- The 6-thread run may need more than the 1-CPU limit; the evidence from the run decides.
