# Performance: k6 load test on kind

Everything on this page was measured on one desktop and comes from the raw files in
[`load/results`](../load/results). The current numbers are from 2026-12-02 on the Phase 3 build (including the
second session-service listener, `CdrSpendListener`, group `session-service-spend`). The earlier Phase 2 numbers
(2026-12-01, before that listener existed) are kept at the end for comparison. Measured values are not estimated
or extrapolated. Where a number is derived from measured ones, the text says so and shows the arithmetic.
Decimals shown here are **truncated, never rounded up**; the raw values are in the JSON file named in each row.

## Headline

**The event-latency SLO (99 % of station events applied within 2 s) held at 100 stations, failed at 300 stations
with listener concurrency 3 in 2 of 4 runs (this one and Phase 2's B), and failed at 600 stations with both 3 and 6
threads.** The evidence points to the number of session-service listener threads rather than Postgres commit
latency as the limit: doubling the threads from 3 to 6 raised the SLI at
600 stations from 0.0928 to 0.5134 and at 300 stations from 0.9310 to 1, while the per-event time hardly moved. This is one run per cell, so it is evidence, not proof.
Six threads (one per partition of `ocpp.station-events`) is still not enough for the SLO at 600 stations.

| | 300 stations | 600 stations |
|---|---|---|
| Concurrency 3 (Hikari pool 10) | SLI 0.9310, failed | SLI 0.0928, failed, 94,188 events behind when k6 ended |
| Concurrency 6 (Hikari pool 12) | SLI 1, passed | SLI 0.5134, failed, 7,591 events behind when k6 ended |

The OCPP round trip never came close to its threshold: p95 was at most 9 ms and every check passed in every run,
so the k6 thresholds (which only look at the gateway) passed in all six runs even when the SLO failed. Exit codes
(see [Exit codes](#exit-codes)) were 98 (SLI below target) for 300 at concurrency 3 and for both 600 runs, and 0
for the rest. Each configuration at 300 and 600 stations was run once, so see [Bottleneck](#bottleneck) for how
much the comparison can carry.

## What the test does

[`load/k6/ocpp-sessions.js`](../load/k6/ocpp-sessions.js), run by
[`scripts/load-test.ps1`](../scripts/load-test.ps1):

- **Stations.** One k6 virtual user is one station `CF-<1000 + VU>` with one WebSocket using
  subprotocol `ocpp1.6` (`k6/websockets` module of k6 v2.4.0).
- **Session loop.** Each connection sends `BootNotification`, then runs charging sessions back to
  back until the end of the test:
  - `Authorize` (`CARD-001`)
  - `StartTransaction`
  - six `MeterValues` one second apart, with `Energy.Active.Import.Register` rising by 50 Wh each
  - `StopTransaction`

  That is 9 CALLs per session. 8 of them produce a Kafka event; `Authorize` does not.
- **Scenario.** `ramping-vus`: 0 to N stations over 1 minute, then hold N for 5 minutes (`-Duration 5m`,
  `-Ramp 1m`, the defaults). Same as Phase 2; nothing was shortened.
- **Metrics and thresholds.** `ocpp_call_rtt_ms` measures CALL sent to CALLRESULT received;
  `sessions_completed` counts sessions. The thresholds are `ocpp_call_rtt_ms p(95) < 500` and
  `checks rate > 0.99`. A check fails on a CALLERROR, a non-Accepted status, a 10 s timeout, or a
  WebSocket that does not open.
- **Network path.** k6 runs in Docker on the `kind` docker network and connects straight to the
  gateway NodePort (`ws://chargeflow-control-plane:30080/ocpp`). It does not go through Docker
  Desktop's host port forwarding.
- **No other traffic.** `load-test.ps1` scales the `station-simulator` Deployment to 0 before the
  run, waits 20 s, and restores the previous replica count afterwards. It does the same for
  `anomaly-service`: k6 uses one card for every VU, so the service would only report card overlaps and add load
  on the shared Postgres.
- **Drain.** After k6 ends, the script waits until the three consumer groups (`session-service`,
  `session-service-spend`, `billing-service`) have **committed** lag 0, read with
  `kafka-consumer-groups.sh --describe` inside `kafka-0`. It then waits 30 s for a final scrape.
- **Prometheus window.** The queries cover k6 start to the end of the drain, so events applied
  late still count, as late.
- **Between runs** the driver waited 6 minutes, so the 5 m rolling SLI of one run does not leak into the next.

### Exit codes

`load-test.ps1` exits with:

- k6's code when that is non-zero (99 = a k6 threshold failed)
- otherwise 97 when the consumers did not drain within `-DrainMinutes` (default 20)
- otherwise 98 when the window SLI is below `-SloTarget` (default 0.99)
- otherwise 0

Each case prints a warning.

## Environment

The same desktop as Phase 2.

| | |
|---|---|
| CPU | 13th Gen Intel Core i7-13700KF, 16 cores / 24 threads |
| RAM | 95.8 GB (host, as reported by Windows) |
| OS | Windows 11 Pro 10.0.26300 |
| Docker | Docker Desktop, engine 29.10.1; Docker reports 24 CPUs and 46.94 GiB memory |
| kind | v0.33.0, one node (kubelet v1.37.0); no CPU or memory limit on the node container; node capacity 24 CPU, 49,221,648 Ki |
| k6 | `grafana/k6:2.4.0`, in a container on the same host |
| Cluster | `./scripts/kind-up.ps1 -WithObservability` with images built from commit `ac39f80` (clean tree), freshly created for these runs; 0 pod restarts in every window |
| metrics-server | not installed in kind. Per-pod CPU and memory come from Prometheus cAdvisor metrics, the node and the k6 container from `docker stats` every 10 s |
| Postgres storage | kind's `standard` local-path volume on the node's filesystem inside Docker Desktop's WSL 2 VM |

Chart values in effect (`deploy/helm/chargeflow/values.yaml` before the `perf` commit that follows these runs,
`deploy/helm/chargeflow-infra/values.yaml`):

| Pod | Replicas | CPU request / limit | Memory request / limit |
|---|---|---|---|
| ocpp-gateway, session-service, billing-service, api-dashboard | 1 each | 100m / 1 | 320Mi / 640Mi (JVM heap 75 % of the limit) |
| station-simulator, anomaly-service | 0 during the runs | | |
| kafka (KRaft, single broker; `ocpp.station-events` and `billing.cdr-created` have 6 partitions) | 1 | 200m / 1 | 512Mi / 1Gi |
| postgres 16 | 1 | 100m / 1 | 128Mi / 512Mi |
| redis 7 | 1 | 50m / 500m | 64Mi / 256Mi |

Settings that differ between the two configurations (session-service only; billing-service stayed at
concurrency 3 and pool 10 throughout):

| | Concurrency 3 runs | Concurrency 6 runs |
|---|---|---|
| `spring.kafka.listener.concurrency` | 3 (`application.yml` default) | **6** |
| Hikari `maximum-pool-size` | 10 (Spring default) | **12** |
| How it was set | chart defaults | `helm upgrade --reuse-values --set services.session-service.env.SPRING_KAFKA_LISTENER_CONCURRENCY=6 --set services.session-service.env.SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=12`, then waited for the rollout and checked the variables in the pod |

**The override applies to both session-service listeners.** `spring.kafka.listener.concurrency` is a global
Spring Boot property: both `StationEventListener` (group `session-service`, `ocpp.station-events`) and
`CdrSpendListener` (group `session-service-spend`, `billing.cdr-created`) use the same container factory and
neither sets its own `concurrency`. At 6 that is 2 containers x 6 threads = up to 12 database connections, hence
the pool of 12. The CDR topic carries about one record per session (32,138 at 600 stations against 257,704
station events), so the spend containers are nearly idle and the extra threads that matter are the station-event
ones.

Other settings that matter (unchanged from Phase 2): Spring profile `dev` (so `dev.chargeflow` logs at DEBUG),
`tracing.enabled=true` with 10 % sampling, ServiceMonitor scrape interval 15 s.

Commands (the matrix was driven by a throwaway script that ran these in order with a 6 minute pause after each):

```powershell
./scripts/kind-up.ps1 -WithObservability
./scripts/load-test.ps1 -Stations 1 -Duration 20s -Ramp 5s        # smoke
./scripts/load-test.ps1 -Stations 100 -Duration 5m
./scripts/load-test.ps1 -Stations 300 -Duration 5m
./scripts/load-test.ps1 -Stations 600 -Duration 5m
helm --kube-context kind-chargeflow upgrade chargeflow deploy/helm/chargeflow -n chargeflow --reuse-values `
  --set services.session-service.env.SPRING_KAFKA_LISTENER_CONCURRENCY=6 `
  --set services.session-service.env.SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE=12 --wait
./scripts/load-test.ps1 -Stations 300 -Duration 5m
./scripts/load-test.ps1 -Stations 600 -Duration 5m
./scripts/kind-down.ps1
```

## Results

All runs were on the same cluster, in the order below. The smoke run passed (2 sessions, 17 events, SLI 1).

| Stations | Concurrency | Run (raw files) | Exit code | Checks failed | RTT p95 / p99 / max (ms) | Sessions completed (k6) | CDRs created | Gateway peak msg/s (1 m rate) | Peak sessions/min | Events applied | **SLI (within 2 s)** |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | 3 | [`20261202-031325-1st`](../load/results/20261202-031325-1st.json) | 0 | 0 of 20 | 7 / 22 / 26 | 2 | 2 | 0.88 | 5.33 | 17 | 1 |
| 100 | 3 | [`20261202-032115-100st`](../load/results/20261202-032115-100st.json) | 0 | 0 of 48,440 | 3 / 24 / 71 | 5,360 | 5,360 | 149.73 | 999.99 | 42,980 | **1** (42,980 of 42,980) |
| 300 | 3 | [`20261202-033441-300st`](../load/results/20261202-033441-300st.json) | **98** | 0 of 145,239 | 7 / 37 / 109 | 16,071 | 16,071 | 449.4 | 3,005.33 | 128,868 | **0.9310** (119,978 of 128,868) |
| 600 | 3 | [`20261202-034807-600st`](../load/results/20261202-034807-600st.json) | **98** | 0 of 290,514 | 8 / 37 / 83 | 32,146 | 32,146 | 897.11 | 5,981.33 | 257,768 | **0.0928** (23,941 of 257,768) |
| 300 | 6 | [`20261202-040828-300st`](../load/results/20261202-040828-300st.json) | 0 | 0 of 145,239 | 8 / 38 / 137 | 16,071 | 16,071 | 448.95 | 2,996 | 128,868 | **1** (128,868 of 128,868) |
| 600 | 6 | [`20261202-042153-600st`](../load/results/20261202-042153-600st.json) | **98** | 0 of 290,442 | 9 / 38 / 81 | 32,138 | 32,138 | 897.04 | 5,985.33 | 257,704 | **0.5134** (132,316 of 257,704) |

(Each row's `.cluster.json` sits next to its k6 summary.)

- **Events applied and the SLI** are exact counter differences between k6 start and the end of the drain, summed
  over the session-service pod, from `chargeflow_session_event_latency_seconds_count` and its `le="2.0"` bucket,
  as in Phase 2. The 300 and 600 station runs again apply exactly the events k6 caused (for example 128,868 at 300
  stations in both configurations).
- **Nothing lost.** CDRs created equals completed sessions in every run. Nothing was lost or dead-lettered, only
  late.
- **Event latency quantiles** (`histogram_quantile` estimates, seconds). The buckets are 0.1, 0.25, 0.5, 1, 2, 5 s
  and +Inf; "5" is the largest finite bucket bound, meaning "more than 2 s", not a measured 5 s:

  | | p50 | p95 | p99 |
  |---|---|---|---|
  | 100, c3 | 0.050 | 0.095 | 0.099 |
  | 300, c3 | 0.063 | 3.06 | 5 |
  | 600, c3 | 5 | 5 | 5 |
  | 300, c6 | 0.050 | 0.096 | 0.154 |
  | 600, c6 | 1.57 | 5 | 5 |

- **Committed lag when k6 ended, and time to drain** (read with `kafka-consumer-groups.sh`):

  | | `session-service` | `session-service-spend` | `billing-service` | Drain time after k6 |
  |---|---|---|---|---|
  | 100, c3 | 0 | 0 | 0 | 13 s |
  | 300, c3 | 0 | 0 | 0 | 12 s |
  | 600, c3 | **94,188** | 4 | 1 | **294 s** |
  | 300, c6 | 0 | 0 | 0 | 12 s |
  | 600, c6 | **7,591** | 3 | 0 | **47 s** |

  The 300-station c3 run shows 0 at the moment k6 ended, but it had a backlog during the run: client-side
  `records_lag_max` peaked at 110 (summed per partition 156) and the SLI failed. Client-side lag counts from the
  fetch position and under-reports; peaks for the other runs were 0 (100, c3), 0 (300, c6), 17,195 / 79,241
  (600, c3) and 3,700 / 5,386 (600, c6) for max / summed.

## CPU and memory per pod

Over the evaluation window (k6 start to the end of the drain): average / maximum of the 1 m CPU rate sampled every
15 s in cores, the share of CFS periods in which the container was throttled, and the maximum working-set memory.
Truncated to 0.001 core, 0.1 % and 1 MiB. Raw values are `cpu_cores_avg`, `cpu_cores_max`, `cpu_throttled_ratio`
and `memory_working_set_max` in the `.cluster.json` files.

| Pod (limit) | 100, c3 | 300, c3 | 600, c3 | 300, c6 | 600, c6 |
|---|---|---|---|---|---|
| session-service (1 CPU, 640Mi) | 0.150 / 0.271, 0.4 %, 298 MiB | 0.276 / 0.359, 0.2 %, 306 | 0.293 / 0.452, 0.0 %, 351 | 0.316 / 0.446, 1.2 %, 307 | **0.402 / 0.583, 0.2 %, 362** |
| postgres (1, 512Mi) | 0.087 / 0.110, 0.0 %, 122 | 0.236 / 0.296, 0.1 %, 170 | 0.292 / 0.446, 0.3 %, 247 | 0.233 / 0.307, 0.2 %, 345 | 0.408 / 0.539, 0.6 %, 368 |
| kafka (1, 1Gi) | 0.245 / 0.336, 16.3 %, 529 | 0.290 / 0.420, 17.5 %, 639 | 0.369 / 0.545, 26.5 %, 734 | 0.323 / 0.417, 18.4 %, 827 | 0.364 / 0.484, 20.8 %, 860 |
| ocpp-gateway (1, 640Mi) | 0.084 / 0.197, 0.2 %, 282 | 0.120 / 0.177, 0.0 %, 342 | 0.111 / 0.260, 0.0 %, 431 | 0.114 / 0.161, 0.0 %, 467 | 0.176 / 0.263, 0.0 %, 481 |
| billing-service (1, 640Mi) | 0.051 / 0.094, 0.0 %, 242 | 0.065 / 0.084, 0.0 %, 243 | 0.071 / 0.108, 0.0 %, 245 | 0.057 / 0.074, 0.0 %, 246 | 0.090 / 0.121, 0.0 %, 249 |

**Concurrency 6 at 600 stations kept session-service at a peak of 0.583 of its 1-CPU limit** (average 0.402,
throttled in 0.2 % of periods). Postgres peaked at 0.539 cores. The kind node peaked at 269.94 % of one host CPU
(out of 2,400 %) and the k6 container at 47.48 %, so the machine was not the limit. Kafka was throttled in 16 to 26
% of periods in every run, as in Phase 2, at an average use of at most 0.369 cores.

## Bottleneck

Evidence from the `.cluster.json` files. "Listener time" and "listener threads busy" come from
`spring_kafka_listener_seconds*`, which counts both session-service listener containers; the CDR spend container
handles about one record per 8 station events, so it is a small part of the totals. Values are truncated.

| | 100, c3 | 300, c3 | 600, c3 | 300, c6 | 600, c6 |
|---|---|---|---|---|---|
| Listener time per record, avg | 4.83 ms | 5.31 ms | 6.92 ms | 5.06 ms | 7.02 ms |
| DB connection held per use, avg (`hikaricp_connections_usage_seconds`) | 3.72 ms | 4.20 ms | 5.78 ms | 3.97 ms | 5.87 ms |
| Slowest single record | 0.797 s | 1.033 s | 1.036 s | 0.706 s | 0.602 s |
| Listener threads busy, peak 1 m average | 0.76 | 3.35 | 3.46 | 2.33 | 6.46 |
| Threads configured (both containers; the spend container is nearly idle, so about 3 or 6 are station-event threads) | 6 | 6 | 6 | 12 | 12 |
| Hikari active max / pool max / pending max | 3 / 10 / 0 | 5 / 10 / 0 | 6 / 10 / 0 | 3 / 12 / 0 | 8 / 12 / 0 |
| Hikari acquire max | 0.45 ms | 0.31 ms | 2.22 ms | 67.8 ms | 4.34 ms |
| session-service CPU max (limit 1) | 0.271 | 0.359 | 0.452 | 0.446 | 0.583 |
| Committed lag when k6 ended (`session-service`) | 0 | 0 | 94,188 | 0 | 7,591 |
| SLI | 1 | 0.9310 | 0.0928 | 1 | 0.5134 |

(A busy figure above the thread count of the station-event container, such as 3.35 with 3 threads, is possible
because the metric also contains the spend container and is a 1 m rate of seconds accumulated per completion, not
a count of occupied threads. Read the busy figures as "saturated or not", not to two digits. The 67.8 ms acquire
maximum in the 300 / c6 run is a one-off, with nothing pending; it is not explained here.)

**How the work is done.** Each listener thread handles one event at a time. An event costs 4.83 to 7.02 ms of
listener time on average (by run), of which 3.72 to 5.87 ms is spent holding a Postgres connection, which is the
event's database transaction. Per-event time rises with load (4.83 ms at 100 stations to about 7 ms at 600),
whatever the thread count.

**Conclusion: the evidence points to the number of listener threads as the limit (one run per cell, so evidence, not proof), and 6 is the most this topic layout allows.**

- *At 600 stations with 3 threads, demand exceeded capacity (single run).* Events per second at peak: 897.11 gateway msg/s
  x 8/9 (`Authorize` makes no event) = 797 events/s. Three threads at 6.92 ms each can do at most 3 / 0.00692 =
  433 events/s. The backlog was 94,188 events when k6 ended and took 294 s to drain; SLI 0.0928.
- *At 600 stations with 6 threads, capacity is about equal to demand (single run).* Six threads at 7.02 ms can do at most 6 /
  0.00702 = 854 events/s against 797 needed, i.e. an average demand of 797 x 0.00702 = 5.5 of 6 threads (93 %, derived from averages, not a measured utilisation). Throughput roughly doubled, the backlog at k6 end fell
  from 94,188 to 7,591, the drain from 294 s to 47 s, and the SLI rose from 0.0928 to 0.5134. It still failed the
  SLO: at that average demand any partition imbalance or hiccup builds a queue. What caused the remaining queue was
  not diagnosed. Kafka was CFS-throttled in 20.8 % of periods but its average send times (1.4 to 1.8 ms) did not
  show it as the limit.
- *At 300 stations the SLI went from 0.9310 to 1, and the threads were not saturated on average either way.*
  Demand is 449.4 x 8/9 = 399 events/s. Three threads at 5.31 ms are 399 x 0.00531 = 2.11 busy, a derived average of 70 % of capacity;
  six threads at 5.06 ms are 399 x 0.00506 = 2.01 busy, a derived average of 33 %. The c3 run failed at a derived average of 70 % utilisation with a
  client-side lag peak of 156 records, which is a transient backlog like Phase 2's failed 300 run (B), and the
  extra headroom at c6 absorbed it. Across Phase 2 and now, 300 stations at concurrency 3 passed twice (0.9952,
  1) and failed twice (0.8688, 0.9310). At concurrency 6 there is one run, a pass. That is consistent with
  headroom, not proof of a pass rate.
- *Postgres commit latency did not scale with concurrency.* Doubling the threads, and with them the concurrent
  transactions (Hikari active max 6 to 8), changed the per-event cost by about +1.5 % at 600 stations (listener time
  6.92 to 7.02 ms, connection held 5.78 to 5.87 ms) and -4.7 % at 300 stations (5.31 to 5.06 ms, 4.20 to 3.97
  ms). If commits had queued on the WAL fsync of the shared volume, the per-event time would have risen with
  concurrency. Postgres stayed at 0.539 cores peak.
- *Commit latency is still the per-thread floor.* 3.72 to 5.87 ms of every event is a database transaction, so the
  ceiling of 6 threads is about 854 events/s on this machine. **No WAL or fsync metrics were collected**, so how
  much of that is fsync is not measured; the statement above is that it does not get worse with 6 concurrent
  committers up to this load.
- *Six is the cap for this layout.* `ocpp.station-events` has 6 partitions and a partition is read by one thread,
  so more than 6 threads for the group gain nothing. Going beyond about 600 stations on this machine needs more
  partitions as well as threads, or a cheaper event transaction.

**Ruled out** (at every load):

- **CPU.** session-service peaked at 0.583 of its 1-CPU limit and was throttled in at most 1.2 % of periods.
- **The connection pool.** Pending connections were 0 in every run; acquiring one took at most 4.34 ms, except
  the one-off 67.8 ms noted above. Hikari active reached 8 of 12 at 600 / c6.
- **The gateway.** RTT p95 was at most 9 ms and the gateway used at most 0.263 cores.
- **The machine.** See the CPU section.

**Limits of this comparison.** One run per cell at 300 and 600 stations; 600 stations at 6 threads is a partial
improvement, not a pass; fsync was not measured; the per-event numbers include the CDR spend container.
Concurrency 6 was chosen from this evidence for session-service (see below); billing-service and anomaly-service
stay at 3 and were not tested at 6.

**What was changed from this.** The session-service default `spring.kafka.listener.concurrency` is now 6 and the
kind chart sets the Hikari pool to 12 (commit `perf(session): listener concurrency 6, Hikari pool 12 on kind`).
After the final review the kind default was raised to 16 (2 containers x 6 threads, plus the counter seeder,
retention and the admin API need headroom); the load-test numbers in this document were measured with 12 and
are unchanged.
`values-azure.yaml` pins session-service to concurrency 3: the Azure pool is 3 and Postgres B_Standard_B1ms allows
35 user connections, so concurrency 6 there needs a matching Hikari pool and a review of `postgres_sku_name`
first (Terraform was not touched; ADR 0015 is not updated).

## Phase 2 results (2026-12-01, before the CDR spend listener)

For comparison; raw files are `load/results/20261201-*`. These ran at concurrency 3, pool 10, on commit `66e2271`,
before `CdrSpendListener` existed.

| Stations | Run | SLI (within 2 s) | Events applied | Peak busy threads (of 3) | Listener time per record |
|---|---|---|---|---|---|
| 1 | [`20261201-042034-1st`](../load/results/20261201-042034-1st.json) | 1 | 17 | | |
| 100 | [`20261201-022852-100st`](../load/results/20261201-022852-100st.json) | 1 | 42,940 | 0.76 | 5.23 ms |
| 300 (A) | [`20261201-022025-300st`](../load/results/20261201-022025-300st.json) | 0.9952 | 128,760 | | |
| 300 (B) | [`20261201-023620-300st`](../load/results/20261201-023620-300st.json) | 0.8688 | 128,868 | 2.98 | 5.52 ms |
| 300 (C) | [`20261201-040205-300st`](../load/results/20261201-040205-300st.json) | 1 | 128,820 | 1.94 | 4.70 ms |
| 600 | [`20261201-042232-600st`](../load/results/20261201-042232-600st.json) | 0.0908 | 257,800 | 2.98 | 6.16 ms |

At 600 stations the Phase 2 run left 79,390 events uncommitted when k6 stopped and took 222 s to drain; session-service
peaked at 0.384 of its CPU limit. The current c3 numbers are close (SLI 0.0928, 94,188 events, 294 s), with a
somewhat higher per-event time (6.92 against 6.16 ms) after the second listener container was added to the same
timer and pod.

Phase 2 caveats that still stand for those files:

- **300 (A) ran with an earlier version of the k6 script.** Unique ids restarted at 1 in every k6 run, so about
  5,569 `Authorize` CALLs (gateway `duplicate` outcome, from Prometheus `increase()`) were answered from the reply
  cache. `Authorize` produces no event, so the event load was the same. The script now prefixes ids with a random
  string per VU. Its `.cluster.json` also lacks the listener and Hikari timing queries.
- **Superseded runs**, committed in [`load/results/superseded`](../load/results/superseded): the first 100-station
  attempt (`20261201-021234-100st`, before the unique-id fix; window SLI 1) and the first 600-station run
  (`20261201-040949-600st`), which waited for client-side `records_lag` and so was evaluated mid-drain; the drain
  check now reads committed lag. Its hand evaluation (`...post-drain.json`) was also mid-drain (SLI 0.0975).
- The Phase 2 runs predate the exit codes 97 and 98 and all exited 0.

## Caveats

- **One machine, one replica of everything.** k6 and the cluster share the host. These numbers say where this
  deployment breaks on this machine, not what production would do.
- **Rolling SLI.** `sli_5m_min` in the JSON is the minimum of the 5 m `good_ratio_5m` recording rule over the
  window, which also covers up to 5 minutes before it. The 6 minute pause between runs avoided that carry-over this
  time. The SLI column above is computed from counter differences inside the window and is not affected either way.
- **The legacy summary format.** k6's `--summary-export` writes `"thresholds": {"p(95)<500": false}`. In this
  format `false` means the threshold was not crossed, so it passed. The `k6_exit_code` of 0 in each `.cluster.json`
  confirms it.
- **The window start.** The window for Prometheus queries starts at k6 start, and counter values are those of the
  last scrape (15 s interval) before it, so up to 15 s before the start can be included. The 1-station smoke has
  exactly 17 events (one BootNotification plus 2 x 8), which shows that nothing else was counted.
- **Concurrency is not recorded in the result JSON.** The `parameters` block of `.cluster.json` does not contain the
  listener concurrency or pool size; the table in [Environment](#environment) and the file names are the record.
  The comment in `load-test.ps1` that says each service runs concurrency 3 describes the chart default at the time
  of the Phase 2 runs.
