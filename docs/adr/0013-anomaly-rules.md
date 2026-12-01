# ADR 0013: Transaction anomaly rules

- Status: Accepted
- Date: 2026-12-01

## Context

Billing prices whatever a station reports. A meter that jumps, a cloned RFID card or a connector
blocked for hours all look like ordinary sessions to it, and an operator only finds them by chance in
a CDR list. We want a short list of "look at this one" sessions, produced from data we already have:
the `SessionCompleted` event (`eventId`, `sessionId`, `stationId`, `connectorId`, `idTag`,
`startedAt`, `stoppedAt`, `chargingEndedAt`, `energyWh`).

## Decision

1. **A new module `anomaly-service`** (port 8086, package `dev.chargeflow.anomaly`, schema
   `anomaly`) consumes `session.completed` in its own consumer group `anomaly-service`
   (`Topics.GROUP_ANOMALY_SERVICE`). It is a separate service, not a step in billing, so a slow or
   failing rule can never delay or block a CDR, and billing's tests and failure policy stay about
   billing. It only observes: no session is rejected, held back or changed.
2. **Three rules**, each a class behind `interface AnomalyRule { String name(); List<Finding>
   evaluate(SessionFact fact, SessionHistory history); }`, pure and tested with fixed instants.
   Thresholds are configuration (`chargeflow.anomaly.*`, environment `CHARGEFLOW_ANOMALY_*`).

   | Rule | Severity | Fires when | Threshold (default) |
   |---|---|---|---|
   | `IMPLAUSIBLE_POWER` | HIGH | `energyWh` over `startedAt..chargingEndedAt` averages above the limit | `max-power-kw` 350; `min-charging-seconds` 10 |
   | `OVERLAPPING_CARD_USE` | HIGH | same `idTag`, different station, `[startedAt, stoppedAt]` intersects one already seen | `overlap-lookback` 48h |
   | `IDLE_ZERO_ENERGY` | MEDIUM | `energyWh = 0` and `startedAt..stoppedAt` longer than the threshold | `idle-zero-energy-minutes` 30 |

   - **`IMPLAUSIBLE_POWER`.** 350 kW is the top of what a DC fast charger delivers today; the
     simulator's AC stations deliver at most 22 kW (23.1 kW with jitter), so a real value above 350 kW
     is a wrong meter register, a wrong clock or a fabricated session. The window ends at
     `chargingEndedAt` (the last energy increase), not at `stoppedAt`: a car left plugged in for two
     hours must not dilute a bad reading. A null `chargingEndedAt` falls back to `stoppedAt`. A window
     under 10 s is ignored, because dividing by a few seconds turns rounding of timestamps into
     thousands of kW. The comparison is exact (`BigDecimal`, no floating point): exactly 350 kW is not a
     finding. The detail records window, energy, average and limit.
   - **`OVERLAPPING_CARD_USE`.** A card is in one place at a time; two stations at once means a
     cloned or shared card. Details decided here:
     - *When:* evaluated when a session arrives, against the `seen_session` rows of the same `idTag`
       at a different station whose interval intersects. Arrival order does not matter; the **arriving**
       session carries the finding, so the first of two overlapping sessions has none (it was clean when
       it arrived). For symmetry the finding's `detail.otherSessions` lists the sessions it overlaps
       (id, station, interval), earliest first, so a reader of either row finds the other side. There is
       one finding per session because of the unique key, hence a list; it is capped at the first 10 and
       `detail.otherSessionCount` carries the total, so a card in use everywhere cannot make a row huge.
     - *Lookback:* only sessions that started at most `overlap-lookback` (48 h) before the arriving
       session are read (see the blind spots).
     - *Intersection:* `a.startedAt < b.stoppedAt and b.startedAt < a.stoppedAt`. Intervals that only
       touch (one stops at the instant the other starts) do not count: a driver can swap stations
       back to back and the clocks of two stations agree to the second at best.
     - *Same station* never counts (two sessions on two connectors of one station are a different
       question), and a **null `idTag`** is ignored: there is nothing to compare.
     - *Concurrency:* two overlapping sessions may be consumed at the same moment by two listener
       threads on different partitions, and both would miss each other. The service therefore takes a
       transaction-scoped Postgres advisory lock on the card (`pg_advisory_xact_lock(hashtextextended(
       idTag, 0))`) before it reads the history, so the second transaction sees the first one's row.
   - **`IDLE_ZERO_ENERGY`.** A session of more than 30 minutes that delivered nothing: a car that
     does not charge occupying a connector, or a session nobody stopped. MEDIUM because it has innocent
     explanations (a driver who forgot to start the charge) and costs nothing but a connector. The
     duration is `startedAt..stoppedAt`; with no energy there is no charging window to measure. Exactly
     30 minutes is not a finding.
3. **Data.** Flyway `V1__anomaly.sql`: `seen_session` (primary key `session_id`; the history the
   overlap rule reads), `anomaly` (`id` UUID, `session_id`, `rule`, `severity`, `detail` JSONB,
   `detected_at`, `explanation` TEXT NULL, **`UNIQUE (session_id, rule)`**) and `processed_event`
   (`event_id` primary key). `explanation` is reserved for a human-readable text added later; no rule
   writes it.
4. **Idempotency, twice.** One transaction per event: insert into `processed_event` (a redelivered
   `eventId` stops here and does nothing), lock the card, run the rules, insert findings with
   `ON CONFLICT (session_id, rule) DO NOTHING`, insert the session into `seen_session`. A session
   replayed under a new `eventId` passes the first guard but cannot create a second finding or a second
   history row.
5. **Failure policy as in ADR 0008.** An unparsable record, a missing mandatory field, negative
   energy or a stop before the start is a `PoisonEventException` and goes straight to
   `session.completed.dlt` without stopping the consumer; outages pause the container and retry until
   they heal; anything else is retried for `chargeflow.anomaly.retry.max-elapsed` (32 s) and then
   dead-lettered. The DLT is the same topic billing uses; the Kafka headers of a dead-lettered record
   name the consumer group that failed on it. `ConsumerErrorHandling` and `KafkaListenerThreads` (ADR
   0009, platform threads for the Kafka listeners) are **copied** into the module, as session-service
   and billing-service already hold copies. The duplication is deliberate: each service owns its
   failure policy and can change it without a coordinated release of a shared library, and `common`
   stays free of Spring Kafka. The cost is that a fix to the policy must be made three times; the copies
   have their own tests so drift is visible. A missing `chargingEndedAt` is not poison, it is tolerated.
6. **Read side.** `GET /api/anomalies?rule=&from=&to=&page=&size=` in api-dashboard, read-only over
   the `anomaly` schema like the other tables it reads (ADR 0005), newest first by `detected_at`, with
   the common token authentication (ADR 0010) and paging. The endpoint is a list; there is no write
   or acknowledge operation.

## Why rules and not a model

- With the data in an event (one energy figure, three timestamps, a card, a station) a model would
  have nothing to learn from that a threshold does not already say, and there is no labelled history of
  frauds or faults to train or even evaluate one on.
- Each finding must be explainable to the person who gets the call: "5 kWh in 11 seconds is 1 600 kW,
  the limit is 350" can be argued with and fixed; a score cannot.
- Thresholds are physical or contractual facts (350 kW, one card in one place), not statistical ones,
  so they do not drift with traffic and need no retraining.
- A model can still come later, fed by the findings and by what operators do with them; `explanation`
  and the `detail` JSON are where that would attach.

## Known blind spots

- **No time series.** The rules see the average of the whole session. A reading that jumps and
  recovers, or a short burst far above the limit inside a long, otherwise slow charge, is invisible
  because the average stays below the limit. Only meter-value level data would show it.
- **Everything is as trustworthy as the station.** A station that lies consistently (energy and
  timestamps both consistent) is not found; a station with a wrong clock that shifts both ends of a
  session is not found either, and one with a wrong clock can *cause* overlap findings for a card
  that is in only one place.
- **Overlap needs the card.** Sessions without an `idTag` are ignored. Overlap is only found once the
  second session has *completed*, not while both are running, and an overlap with a session that
  arrives much later is found only if the history still holds the first one.
- **One finding per session and rule.** A replayed session never gets a changed finding, even if
  thresholds changed in between; changing a threshold does not re-evaluate history.
- **Order of arrival decides which side is flagged.** The later arrival carries the finding; the
  earlier session of the pair has none (the detail on the later one names it).
- **The card is one string.** A card shared on purpose by a fleet (several drivers, one tag) looks
  like a clone; the rule has no notion of fleets or of an allowed concurrency.
- **A replay under a new `eventId` re-runs the overlap check against a grown history.** It passes the
  `processed_event` guard and meets `UNIQUE (session_id, rule)` only when it has a finding to insert, so
  it can flag the *first* session of a pair, if the second one has been seen since. The pair then has a
  finding on each side. This is harmless and rare (replays normally keep their `eventId`).
- **Sessions longer than the lookback are not compared.** `OverlappingCardUse` reads only sessions
  that started at most `chargeflow.anomaly.overlap-lookback` (default 48 h, must be positive) before the
  arriving one, to bound the history query by the `(id_tag, started_at, stopped_at)` index. A session that
  lasted longer than that and overlaps a later one at another station is not found. Raise the setting if
  such sessions are plausible; the cost is a longer index range per arriving session.
- **Normal dev traffic is clean because of how the simulator assigns cards.** Each simulated station
  uses one fixed card for its lifetime (`id-tags[stationIndex % id-tags.size()]`), so three stations with
  three cards never share one. Had the simulator drawn a card at random per session, the same card would
  regularly be "at two stations at once" (sessions last 8 to 18 simulated minutes while a station starts
  a new one every ~11 real seconds) and the rule would fire on every run. With more stations than
  cards the simulator logs a warning and the rule can fire. `NormalTrafficTest` mirrors the assignment.
- **Thresholds are one size for all stations.** 350 kW is right for a DC network and far too loose
  for a station that can only deliver 22 kW; there is no per-station or per-connector limit.

## Retention (out of scope)

`seen_session`, `processed_event` and `anomaly` only grow. The overlap rule only reads sessions that
started within `overlap-lookback` (48 h) of the arriving one, so `seen_session` rows older than a few
days are dead weight and can be deleted; `processed_event` rows are needed only as long as Kafka can
still redeliver the event. **No job exists in this change**, and none of the existing indexes leads on
`stopped_at` or `processed_at`, so a cleanup must be written with its own index (or by partitioning on
time and dropping partitions), or it will scan the table; do that before the service runs for long on
real traffic. Findings are kept.

## Consequences

- Billing and anomaly detection share only a topic: either can be down, slow or replayed without the
  other noticing. The price is one more consumer group, one more Deployment and one more schema.
- A single listener thread per partition group writes to Postgres under a per-card advisory lock;
  contention is per card, so it does not limit throughput across cards.
- Operators get a list, not an alert: nothing pushes a finding anywhere yet. The API and the
  `chargeflow_anomaly_findings_total` counter (labels rule, severity, outcome) are the hooks.
- The `session.completed.dlt` topic now has two producers; a record in it can come from billing or
  from this service and the headers say which.
