# ADR 0017: Transaction counter seeding, dedupe and outbox retention, listener concurrency

- Status: Accepted
- Date: 2026-12-02

## Context

Three gaps from Phases 2 and 3 were documented but open:

1. **The Redis transaction-id counter could repeat an id.** The gateway took ids from `INCR` on
   `chargeflow:transaction-id`. If Redis lost the key or rolled back (a flush, a restore, a Managed Redis
   failover that loses the last writes, see [ADR 0015](0015-azure-target.md)), the counter restarted below
   ids that stored sessions already had.
2. **Dedupe and outbox tables grew without limit.** `processed_event` (session-service and anomaly-service)
   and published `outbox` rows (billing-service) were never pruned.
3. **The load-test bottleneck was unresolved**, and had been measured before the CDR spend listener existed
   ([performance.md](../performance.md)).

Constraint: the gateway has no database, and a missing counter must never silently hand out ids from 1.

## Decision

### A. Seed the counter from Postgres; the gateway refuses while the key is missing

- `RedisTransactionIdGenerator` (gateway) runs a Lua script that increments `chargeflow:transaction-id` only if
  the key exists. If the key is missing it throws `TransactionIdUnavailableException`, the StartTransaction
  is answered with the OCPP CALLERROR `InternalError` ("Transaction ids are not available yet, please retry"),
  nothing is published, and the counter `chargeflow.gateway.transaction.id.unavailable` is incremented.
  The station retries; the simulator reconnects and starts a new session.
- `TransactionCounterSeeder` (session-service) reads `max(transaction_id)` from `charging_session` (0 for an
  empty table) and runs the raise-only Lua script (`TransactionCounterScripts.RAISE_TO` in `common`): the key
  is set to that value only if it is missing or lower, never lowered. It runs once at startup (before the
  service reports ready) and then every `chargeflow.session.counter-seed-interval` (default 60 s). A Redis or
  database failure is logged and retried on the next tick; it never stops the service.

### Retention

| Table | Service | Property | Default | Zero |
|---|---|---|---|---|
| `processed_event` | session-service | `chargeflow.session.retention.processed-event` | 14 days | disables |
| `processed_event` | anomaly-service | `chargeflow.anomaly.retention.processed-event` | 14 days | disables |
| published `outbox` rows | billing-service | `chargeflow.billing.retention.outbox` | 7 days | disables |

- A job runs hourly (`chargeflow.<service>.retention.interval`, default `1h`; it also runs once right after startup) and deletes in batches of `batch-size` (default 5000) with
  `FOR UPDATE SKIP LOCKED` on `ctid`, so no long lock or transaction, and concurrent replicas delete each row
  once. Unpublished outbox rows are never deleted.
- Session and anomaly loop until a batch is short. Billing stops after `max-batches-per-run` (default 100)
  batches and leaves the rest for the next run, and runs on its own two-thread scheduler, so a large backlog can
  never starve the outbox relay. Flyway migrations add an index on `processed_event(processed_at)` (session V5,
  anomaly V2) and a partial index on `outbox(published_at)` (billing V3).
- Metrics: `chargeflow.retention.deleted{table}` (`processed_event` or `outbox`) and
  `chargeflow.retention.failures`. A failure is logged and retried at the next run.
- **Why 14 days for `processed_event`:** Event Hubs keeps events for at most 7 days (the Standard maximum,
  ADR 0015), so any event a consumer can still be redelivered is within the window and is still deduplicated.
  14 days keeps a margin of a full second week over the broker's retention, including a consumer group reset
  to the earliest offset. Published `outbox` rows have already reached Kafka; 7 days keeps them for diagnosis.
- Not covered: `cdr_applied`, `card_spend`, `seen_session` and `anomaly` are business data or dedupe keys
  and stay unpruned.

### Listener concurrency 6 as the session-service default, Azure pinned to 3

The load test rerun ([performance.md](../performance.md)) at 600 stations raised the SLI from 0.0928 (3
threads) to 0.5134 (6 threads) with the per-event time hardly changing, and at 300 stations from 0.9310 to 1.
The evidence points to listener threads, not Postgres commit latency, as the limit (one run per cell; it is
evidence, not proof, and 600 stations still fails the SLO at 6). Therefore session-service defaults to
`spring.kafka.listener.concurrency: 6` (one thread per partition of `ocpp.station-events`) and a Hikari pool of
12 (two listener containers times 6); the kind chart sets the pool to 12 as well.

**Azure stays at 3.** `values-azure.yaml` pins `SPRING_KAFKA_LISTENER_CONCURRENCY` to 3 and the Hikari pool to
3, because Postgres on Azure is `B_Standard_B1ms` with 35 user connections (ADR 0015). Before raising either on
Azure, review `postgres_sku_name` and the pool together: 6 threads in each of the two listener containers want a pool of
about 12, and the connection budget in [azure.md](../azure.md) (First-apply checks) must be rechecked against it.
`scripts/helm-azure-check.ps1` asserts the pin.

## Rejected

**B. The gateway allocates ids from a Postgres sequence.** Airtight (the sequence cannot go backwards), but it
gives the gateway a database and a synchronous database call on every StartTransaction, and a Postgres outage
would stop all charging starts at the gateway instead of only delaying processing behind Kafka. That is a large
change for a small, now bounded, risk.

## Consequences

- **First-boot dependency.** On a brand-new environment (or after Redis lost the key) the gateway cannot issue
  ids until session-service has started once and seeded the key. Until then StartTransaction gets an
  `InternalError` and the metric above counts it. The e2e test waits for the key before launching the
  simulator; the kind smoke test tolerates a few errors because it waits for completed sessions.
- **One seed interval of exposure after a partial rollback.** If the key is present but lower than the highest
  stored id (a failover that lost the last increments), ids can repeat until the next seed run raises it:
  at most `counter-seed-interval` (60 s by default). The natural key `(station_id, transaction_id)` limits the
  damage to sessions of the same station in that window. This replaces the earlier unbounded exposure.
- **The per-minute `max(transaction_id)` is a sequential scan.** There is no index on
  `charging_session.transaction_id` (an index would cost on every insert); the scan is acceptable at current
  volumes. If `charging_session` ever gets no retention and reaches tens of millions of rows, add an index on
  `transaction_id` in a new migration or lengthen the seed interval.
- Retention keeps `processed_event` and published outbox size bounded by 14 and 7 days of traffic. The other
  tables listed above still grow.
- Raising session-service concurrency on Azure is a coupled change (pool, SKU, connection budget), not a
  property edit.
