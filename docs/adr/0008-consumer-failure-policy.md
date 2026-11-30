# ADR 0008: Consumer failure policy

- Status: Accepted
- Date: 2026-11-30

## Context

session-service and billing-service consume Kafka with a `DefaultErrorHandler` that retried every
failure with exponential back-off for about 32 s and then sent the record to `<topic>.dlt` (ADR 0003,
decision 5). That keeps a bad record from blocking its partition, but it treats a database outage like
a bad record: when Postgres is unreachable for longer than the retry window, every event that arrives
is dead-lettered although nothing is wrong with it, and someone has to replay them by hand. On
Kubernetes, a database restart or failover easily takes longer than 32 s.

The failures fall into three groups with different right answers:

- the record is fine but a dependency is unavailable (Postgres down, Kafka not acknowledging);
- the record can never succeed (unparsable, contradictory, no applicable tariff);
- something unexpected, usually a bug.

## Decision

1. **Classify by cause chain.** `ConsumerErrorHandling.isTransient` walks the whole cause chain
   (listener exceptions arrive wrapped in `ListenerExecutionFailedException`) and returns true for
   `TransientDataAccessException`, `DataAccessResourceFailureException`,
   `CannotCreateTransactionException`, an `SQLException` with SQLState class `08` (connection
   exception: when the connection dies mid-transaction the failed rollback is what surfaces), Kafka's
   `TimeoutException`, and `java.util.concurrent.TimeoutException`. The last two are what a failed
   Kafka send looks like: `KafkaSessionCompletedPublisher` and `KafkaOutboxPublisher` wrap the
   producer's `ExecutionException`/`TimeoutException` in an `IllegalStateException`, so the chain,
   not the outer type, tells a broker outage from a bug. A send that the broker rejects for good
   (for example a record that is too large) is not transient.
2. **Transient: retry without a deadline and pause the container.** The back-off function returns an
   `ExponentialBackOff` from 0.5 s, doubling, capped at 30 s per interval, with no maximum elapsed
   time. Spring Kafka's `ContainerPausingBackOffHandler` pauses the listener container for each
   back-off interval instead of sleeping on the consumer thread, so the consumers keep polling (and
   stay in the group) while they fetch nothing. The failed record is re-sought and retried when the
   container resumes. Spring hands the handler the parent concurrent container, so the pause covers
   every partition of the service; that is intended, since the dependency is down for all of them.
   A small `ByFailureBackOffHandler` routes by exception: only transient failures go to the pausing
   handler.
3. **Poison: never retried.** `PoisonEventException` (and billing's `NoApplicableTariffException`, a
   subclass) goes straight to `<topic>.dlt`, as before.
4. **Everything else: bounded, then dead-letter.** Unclassified exceptions keep the old exponential
   back-off with a window of `chargeflow.<session|billing>.retry.max-elapsed` (default `32s`), then
   go to the DLT, partition chosen by the producer (`-1`) because the DLT has fewer partitions. This
   back-off uses Spring Kafka's `DefaultBackOffHandler`: it sleeps only the failing consumer thread,
   and the other consumers of the service keep processing their partitions.
5. **One class per service.** `ConsumerErrorHandling` exists in both services with the same shape, the
   way `PoisonEventException` already does; the services share no code beyond the event contract in
   `common`.

## Consequences

- Positive: a database or broker outage of any length no longer dead-letters good events; they wait in
  Kafka and are processed in order once the dependency is back. Proven by `SessionServiceIT` and
  `BillingServiceIT` (`outageLongerThanRetryWindowDoesNotDeadLetter`), which pause the Postgres
  container well past a 2 s retry window.
- Positive: poison records still leave immediately and bugs still cannot hold a partition forever.
- Negative: a permanent failure misclassified as transient stalls the whole service, every partition
  on every consumer thread, because the pause is container-wide, until someone deploys a fix or moves
  the offset. This is the real cost of the classification choice. It is why the transient list is
  short and explicit, and why unknown exceptions stay bounded instead of being treated as transient
  by default: an unknown exception costs one consumer thread at most the retry window, a wrong
  "transient" costs an outage of the service.
- Negative: during an outage the whole listener container pauses, so partitions that could have
  progressed wait too. For a shared database that is what we want; it would not be for a failure
  that hits only some records, which is why only transient failures pause.
- Neutral: the back-off state resets when the exception type changes between attempts (Spring
  Kafka's default), so during an outage that alternates between, say, connection and rollback
  failures, retries restart at 0.5 s. That only makes retries more frequent, never ends them.
- Neutral: the consumer lag metric rises during an outage instead of the DLT filling up; alerting
  should watch lag (and the latency SLO from ADR 0007), not only the DLT.
