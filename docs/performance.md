# Performance: k6 load test on kind

**These measurements were taken before Phase 3.** Since then session-service runs a second listener container
(`CdrSpendListener`, group `session-service-spend`, default concurrency 3) that does an extra transaction per CDR
(advisory lock, spend upsert, evaluation). The per-CDR work of that listener has not been load-tested, and the
numbers below do not include it. `load-test.ps1` now also waits for that group to drain.

Everything on this page was measured on 2026-12-01 on one desktop and comes from the raw files in
[`load/results`](../load/results). Measured values are not estimated or extrapolated. Where a
number is derived from measured ones, the text says so and shows the arithmetic. Decimals shown
here are **truncated, never rounded up**; the raw values are in the JSON file named in each row.

## Headline

**The event-latency SLO (99 % of station events applied within 2 s) held at 100 stations. At 300
stations it was at its edge: three runs gave SLIs of 0.9952, 0.8688 and 1.0000, so one of the three
failed. At 600 stations it collapsed to 0.0908.** The OCPP round trip never came close to its
threshold. The p95 was at most 13 ms and every check passed in every run, so the k6 thresholds
(which only look at the gateway) passed even when the SLO failed. `load-test.ps1` now also fails on
the SLI; see [Exit codes](#exit-codes).

At 600 stations the limit is proven: session-service's three Kafka listener threads were saturated.
Each thread handles one event at a time, at 4.70 to 6.16 ms per event on average by run, most of it
while holding a database connection. Peak busy threads were 2.98 of 3, and committed lag was 79,390 events when k6
stopped. CPU was not the limit: the session-service pod peaked at 0.384 of its 1-CPU limit and the
whole kind node at 257.28 % of one host CPU (out of 2,400 %).

At 300 stations, the measured peak demand needed only about 62 to 73 % of those three threads (see
the arithmetic below). The failing run was tipped by a transient stall that was not diagnosed.
Postgres commit latency and listener concurrency are equal suspects for the per-event cost. See
[Bottleneck](#bottleneck).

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
- **Scenario.** `ramping-vus`: 0 to N stations over 1 minute, then hold N for 5 minutes. This is the
  brief's full length; nothing was shortened.
- **Metrics and thresholds.** `ocpp_call_rtt_ms` measures CALL sent to CALLRESULT received;
  `sessions_completed` counts sessions. The thresholds are `ocpp_call_rtt_ms p(95) < 500` and
  `checks rate > 0.99`. A check fails on a CALLERROR, a non-Accepted status, a 10 s timeout, or a
  WebSocket that does not open.
- **Network path.** k6 runs in Docker on the `kind` docker network and connects straight to the
  gateway NodePort (`ws://chargeflow-control-plane:30080/ocpp`). It does not go through Docker
  Desktop's host port forwarding.
- **No other traffic.** `load-test.ps1` scales the `station-simulator` Deployment to 0 before the
  run, waits 20 s, and restores the previous replica count afterwards. It does the same for
  `anomaly-service` when that Deployment exists: k6 uses one card for every VU, so the service would only
  report card overlaps and add load on the shared Postgres.
- **Drain.** After k6 ends, the script waits until both consumer groups (`session-service`,
  `billing-service`) have **committed** lag 0, read with `kafka-consumer-groups.sh --describe`
  inside `kafka-0`. It then waits 30 s for a final scrape.
- **Prometheus window.** The queries cover k6 start to the end of the drain, so events applied
  late still count, as late.

### Exit codes

`load-test.ps1` exits with:

- k6's code when that is non-zero (99 = a k6 threshold failed)
- otherwise 97 when the consumers did not drain within `-DrainMinutes` (default 20)
- otherwise 98 when the window SLI is below `-SloTarget` (default 0.99)
- otherwise 0

Each case prints a warning. The runs below were made before this was added; all of them exited 0.
With the current script, 300 (B) and 600 would exit 98.

## Environment

| | |
|---|---|
| CPU | 13th Gen Intel Core i7-13700KF, 16 cores / 24 threads |
| RAM | 95.8 GB (host, as reported by Windows) |
| OS | Windows 11 Pro 10.0.26300 |
| Docker | Docker Desktop 4.101.0, engine 29.10.1, WSL 2.7.3.0, kernel 6.6.114.1-microsoft-standard-WSL2 |
| Docker / WSL limits | no `.wslconfig`; Docker reports 24 CPUs and 46.94 GiB memory |
| kind | v0.33.0, one node `kindest/node:v1.37.0` (containerd 2.3.4); no CPU or memory limit on the node container; node capacity 24 CPU, 48068 Mi |
| k6 | `grafana/k6:2.4.0`, in a container on the same host |
| Cluster | `./scripts/kind-up.ps1 -WithObservability` with freshly built `:dev` images (commit `66e2271` plus this task's uncommitted files, none of which touch the services) |
| metrics-server | not installed in kind, so `kubectl top` is unavailable. Per-pod CPU and memory come from Prometheus cAdvisor metrics (`container_cpu_usage_seconds_total`, `container_memory_working_set_bytes`, `container_cpu_cfs_*`). The node and the k6 container come from `docker stats` every 10 s. |
| Postgres storage | kind's `standard` local-path volume on the node's filesystem inside Docker Desktop's WSL 2 VM |

Chart values in effect (`deploy/helm/chargeflow/values.yaml`, `deploy/helm/chargeflow-infra/values.yaml`):

| Pod | Replicas | CPU request / limit | Memory request / limit |
|---|---|---|---|
| ocpp-gateway, session-service, billing-service, api-dashboard | 1 each | 100m / 1 | 320Mi / 640Mi (JVM heap 75 % of the limit) |
| station-simulator | 0 during the runs (1 otherwise) | 50m / 500m | 256Mi / 384Mi |
| kafka (KRaft, single broker; `ocpp.station-events` has 6 partitions) | 1 | 200m / 1 | 512Mi / 1Gi |
| postgres 16 | 1 | 100m / 1 | 128Mi / 512Mi |
| redis 7 | 1 | 50m / 500m | 64Mi / 256Mi |
| Prometheus | 1 | 100m / none | 400Mi / 1536Mi |
| Tempo | 1 | 50m / none | 128Mi / 768Mi |

Other settings that matter:

- `spring.kafka.listener.concurrency: 3` in session-service and billing-service
- Hikari default pool of 10
- Spring profile `dev`, so `dev.chargeflow` logs at DEBUG
- `tracing.enabled=true` with 10 % sampling
- ServiceMonitor scrape interval 15 s

Commands:

```powershell
./scripts/kind-up.ps1 -WithObservability
./scripts/load-test.ps1 -Stations 1 -Duration 20s -Ramp 5s
./scripts/load-test.ps1 -Stations 100 -Duration 5m
./scripts/load-test.ps1 -Stations 300 -Duration 5m      # three times, see below
./scripts/load-test.ps1 -Stations 600 -Duration 5m
./scripts/kind-down.ps1
```

## Results

All runs were on the same cluster: installed at 02:05 UTC, never redeployed, 0 pod restarts. They
ran in this order:

1. a first 100-station attempt (superseded, see Caveats)
2. 300 (A)
3. 100
4. 300 (B)
5. 300 (C)
6. a first 600-station run (superseded)
7. 1 (smoke)
8. 600

| Stations | Run (raw files) | k6 thresholds | Checks failed | RTT p95 / p99 / max (ms) | Sessions completed (k6) | CDRs created | Gateway peak msg/s (1 m rate) | Peak sessions/min (1 m rate of StopTransaction × 60) | Events applied | **SLI (≤ 2 s)** |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | [`20261201-042034-1st`](../load/results/20261201-042034-1st.json) | pass | 0 of 20 | 2 / 2 / 2 | 2 | 2 | 0.42 | 2.66 | 17 | 1 (17 of 17) |
| 100 | [`20261201-022852-100st`](../load/results/20261201-022852-100st.json) | pass | 0 of 48,395 | 3 / 23 / 71 | 5,355 | 5,355 | 149.73 | 999.99 | 42,940 | **1** (42,940 of 42,940) |
| 300 (A) | [`20261201-022025-300st`](../load/results/20261201-022025-300st.json) | pass | 0 of 145,230 | 13 / 27 / 93 | 16,070 | 16,070 | 448.48 | 2,993.33 | 128,760 | **0.9952** (128,150 of 128,760) |
| 300 (B) | [`20261201-023620-300st`](../load/results/20261201-023620-300st.json) | pass | 0 of 145,239 | 6 / 28 / 124 | 16,071 | 16,071 | 449.11 | 2,999.99 | 128,868 | **0.8688** (111,972 of 128,868) |
| 300 (C) | [`20261201-040205-300st`](../load/results/20261201-040205-300st.json) | pass | 0 of 145,185 | 8 / 28 / 371 | 16,065 | 16,065 | 449.75 | 2,998.66 | 128,820 | **1** (128,820 of 128,820) |
| 600 | [`20261201-042232-600st`](../load/results/20261201-042232-600st.json) | pass | 0 of 290,550 | 11 / 29 / 88 | 32,150 | 32,150 | 897.86 | 6,001.33 | 257,800 | **0.0908** (23,429 of 257,800) |

- **k6 rates.** Averaged over the whole run (361 to 362 s, ramp and tail included), `ws_msgs_sent`
  was 134.05 msg/s at 100 stations, 402.17 to 403.41 at 300 and 804.84 at 600. k6 session rates
  over the same time were 14.83/s, 44.50 to 44.63/s and 89.05/s.
- **Events applied and the SLI** are exact counter differences between k6 start and the end of the
  drain, summed over the session-service pod. The counters are
  `chargeflow_session_event_latency_seconds_count` and its `le="2.0"` bucket, computed as
  `x - x offset W`, not `increase()`. Check: events applied equals k6 answered CALLs
  (`ws_msgs_received`) minus one `Authorize` per k6 session in every run except 300 (A). For
  example, at 600: 289,950 - 32,150 = 257,800. For 300 (A): 144,930 - 16,070 = 128,860, against
  128,760 applied.
- **Nothing lost.** CDRs created equals completed sessions in every run (`/api/stats/summary`
  before and after), and `sessions.active` was the same before and after each run. Nothing was
  lost or dead-lettered, only late.
- **Committed lag.** It was recorded from the 1-station smoke on, after the drain check was fixed
  (see Caveats): 0 at 1 station, and **79,390** at 600 stations, which took **222 s** to drain.
- **Client-side lag.** `kafka_consumer_fetch_manager_records_lag_max` peaked at:

  | | 100 | 300 (A) | 300 (B) | 300 (C) | 600 |
  |---|---|---|---|---|---|
  | `records_lag_max` | 0 | 0 | 231 | 0 | 15,082 |
  | summed per-partition `records_lag` | 0 | 0 | 276 | 0 | 62,441 |

  This metric counts from the fetch position, so it under-reports lag. It is what the Grafana
  panel shows.
- **Event latency quantiles** are `histogram_quantile` estimates (linear interpolation inside a
  bucket), in seconds:

  | | p50 | p95 | p99 |
  |---|---|---|---|
  | 100 | 0.050 | 0.096 | 0.181 |
  | 300 (A) | 0.059 | 0.524 | 1.744 |
  | 300 (B) | 0.067 | 5 | 5 |
  | 300 (C) | 0.077 | 0.242 | 0.466 |
  | 600 | 5 | 5 | 5 |

  The buckets are 0.1, 0.25, 0.5, 1, 2, 5 s and +Inf. "5" is the largest finite bucket bound,
  which Prometheus returns when the quantile lies above it. It means "more than 2 s", not a measured
  5 s.

## CPU and memory per pod

Each cell shows, over the evaluation window (k6 start to the end of the drain):

- the average and maximum of the 1 m CPU rate, sampled every 15 s, in cores
- the share of CFS periods in which the container was throttled
- the maximum working-set memory

Truncated to 0.001 core, 0.1 % and 1 MiB. The raw values are `cpu_cores_avg`, `cpu_cores_max`,
`cpu_throttled_ratio` and `memory_working_set_max` in the `.cluster.json` files.

| Pod (limit) | 100 | 300 (B, failed) | 300 (C, passed) | 600 |
|---|---|---|---|---|
| ocpp-gateway (1 CPU, 640Mi) | 0.060 / 0.095 cores, 0.0 %, 366 MiB | 0.124 / 0.174, 0.0 %, 394 | 0.101 / 0.152, 0.0 %, 398 | 0.123 / 0.254, 0.0 %, 542 |
| session-service (1, 640Mi) | 0.116 / 0.154, 0.0 %, 293 | 0.248 / 0.333, 0.0 %, 302 | 0.214 / 0.285, 0.0 %, 313 | 0.272 / 0.384, 0.0 %, 349 |
| billing-service (1, 640Mi) | 0.031 / 0.039, 0.0 %, 239 | 0.071 / 0.094, 0.0 %, 240 | 0.062 / 0.083, 0.0 %, 247 | 0.085 / 0.119, 0.0 %, 248 |
| api-dashboard (1, 640Mi) | 0.004 / 0.010, 0.0 %, 240 | 0.004 / 0.021, 0.0 %, 242 | 0.002 / 0.005, 0.0 %, 251 | 0.002 / 0.007, 0.0 %, 254 |
| kafka (1, 1Gi) | 0.236 / 0.279, 15.2 %, 648 | 0.289 / 0.343, 16.4 %, 687 | 0.257 / 0.309, 15.3 %, 801 | 0.323 / 0.435, 22.8 %, 832 |
| postgres (1, 512Mi) | 0.087 / 0.115, 0.0 %, 139 | 0.214 / 0.281, 0.2 %, 171 | 0.194 / 0.266, 0.1 %, 203 | 0.280 / 0.402, 0.2 %, 287 |
| redis (0.5, 256Mi) | 0.043 / 0.056, 0.5 %, 45 | 0.081 / 0.100, 1.0 %, 55 | 0.068 / 0.092, 0.5 %, 45 | 0.096 / 0.144, 2.2 %, 93 |

Observability pods at 600 stations: Prometheus 0.008 / 0.011 cores, 307 MiB; Grafana 0.010 / 0.012,
444 MiB; Tempo 0.013 / 0.041, 371 MiB.

**The machine (`docker stats`, 100 % = one host CPU, out of 2,400 %):**

| | 100 | 300 (A) | 300 (B) | 300 (C) | 600 |
|---|---|---|---|---|---|
| kind node, peak CPU | 109.74 % | 246.8 % | 192.34 % | 208.79 % | 257.28 % |
| k6 container, peak CPU | 10.25 % | 25.71 % | 22.95 % | 23.87 % | 45.83 % |
| kind node memory at the last sample | 4.343 GiB | 4.172 GiB | 4.422 GiB | 4.541 GiB | 4.987 GiB |
| k6 memory at the last sample | 59.34 MiB | (container already gone) | 144.2 MiB | 146 MiB | 272.3 MiB |

The memory figures are **at the last sample, not peaks**: the sampler kept only the last memory
reading. Docker reports 46.94 GiB available. **The machine was not the limit.**

## Bottleneck

Evidence from the `.cluster.json` files (300 (A) predates these queries). Values are truncated to
two decimals of a millisecond or thread, and three decimals of a core:

| | 100 | 300 (B, failed) | 300 (C, passed) | 600 |
|---|---|---|---|---|
| Listener time per record, avg (`spring_kafka_listener_seconds`) | 5.23 ms | 5.52 ms | 4.70 ms | 6.16 ms |
| DB connection held per use, avg (`hikaricp_connections_usage_seconds`) | 4.00 ms | 4.30 ms | 3.51 ms | 4.92 ms |
| Slowest single record (max of `spring_kafka_listener_seconds_max`) | 1.235 s | 1.235 s | 1.222 s | 0.310 s |
| Listener threads busy, peak 1 m average (of 3) | 0.76 | **2.98** | 1.94 | **2.98** |
| Hikari active max / pending max / acquire max | 3 / 0 / 0.42 ms | 3 / 0 / 0.42 ms | 3 / 0 / 0.32 ms | 3 / 0 / 0.31 ms |
| session-service CPU max (limit 1) / throttled | 0.154 / 0.0 % | 0.333 / 0.0 % | 0.285 / 0.0 % | 0.384 / 0.0 % |
| Committed lag when k6 ended | not recorded | not recorded | not recorded | 79,390 |
| SLI | 1 | 0.8688 | 1 | 0.0908 |

**How the work is done.** session-service handles events one at a time per listener thread, with
`concurrency: 3` threads sharing the 6 partitions of `ocpp.station-events`. An event costs 4.70 to
6.16 ms of listener time on average (by run), and 3.51 to 4.92 ms of that is spent holding a
Postgres connection, which is the event's database transaction.

**Proven at 600 stations.** The listener threads were saturated. The derived demand needs about 4.9
threads:

- events per second: 897.86 gateway msg/s peak × 8/9 (Authorize makes no event) = 798 events/s
- busy threads needed: 798 events/s × 6.16 ms ≈ 4.9

Only 3 threads exist. The measured busy figure was 2.98 of 3, committed lag reached 79,390, and the
SLI fell to 0.0908.

**Not proven at 300 stations.** By the same arithmetic, peak demand was about 449 × 8/9 = 399
events/s. That is 399 × 4.70 ms ≈ 1.87 busy threads in run C and 399 × 5.52 ms ≈ 2.20 in run B,
roughly 62 to 73 % of the three threads. Run B's peak of 2.98 busy threads is therefore not
steady-state demand above capacity. It was a transient backlog: something stalled processing for
a while, and the threads then ran flat out to catch up (client lag peaked at 276 records). What
stalled was not identified. The single slowest record took about 1.2 s in runs 100, B and C alike,
so one slow record does not explain B on its own.

**Ruled out** (at every load, for the per-event cost):

- **CPU.** session-service never used more than 0.384 of its 1-CPU limit and was not throttled.
- **The connection pool.** At most 3 of 10 connections were active, one per listener thread.
  Nothing waited for a connection, and acquiring one took at most 0.42 ms.
- **The gateway.** RTT p95 was at most 13 ms, and the gateway used at most 0.254 cores.

**Not ruled out, equal suspects for the per-event cost:**

- **Postgres commit latency.** 3.51 to 4.92 ms of each event is spent holding a connection. That
  is mostly the transaction and its commit (WAL fsync) on a local-path volume inside the WSL 2 VM.
  No Postgres metrics (WAL or commit timings) were collected. Postgres used at most 0.402 of its
  1-CPU limit.
- **Listener concurrency.** Three serial threads put a hard ceiling of 3 ÷ per-event time on
  throughput, whatever the per-event time is.
- **Kafka.** The broker was CFS-throttled in 15.2 to 22.8 % of periods in every run, even at 100
  stations where the SLI was 1, at an average use of at most 0.323 of its 1-CPU limit. Average Kafka
  send times stayed between 0.761 and 1.707 ms, so it did not show up as the limit, but it is not
  excluded as the cause of run B's stall.

**Next measurement (not run).** Two runs would separate the suspects:

1. 300 and 600 stations with `spring.kafka.listener.concurrency: 6`. The topic already has 6
   partitions; with more partitions, more threads would also help. If per-event time stays near the
   values above and the SLI holds at 600, concurrency was the limit. If per-event time rises with
   concurrency, Postgres commit latency was.
2. The same load with Postgres commit and WAL timings collected (`pg_stat_wal`, or a
   postgres-exporter). This would show how much of the 3.51 to 4.92 ms is fsync.

Neither was run; no number here should be read as the result of either.

## Caveats

- **One machine, one replica of everything.** k6 and the cluster share the host. These numbers say
  where this deployment breaks on this machine, not what production would do.
- **Run order and the rolling SLI.** `sli_5m_min` in the JSON is the minimum of the `good_ratio_5m`
  recording rule over the window. That 5 m rule also covers up to 5 minutes before the window, so
  after a loaded run it carries that run's bad events into the next window:
  - The 100-station run shows 0.9715 because it started 2.5 minutes after run 300 (A) ended.
  - The smoke shows 0 because it followed the first 600-station run.

  The SLI column above is computed from counter differences inside the window only and is not
  affected.
- **300 (A) ran with an earlier version of the k6 script.** In that version, unique ids restarted
  at 1 in every k6 run. The gateway remembers replies per station, unique id and payload, so
  `Authorize` CALLs whose ids had been used before were answered from the reply cache instead of
  being processed. Their number is about 5,569: the gateway's `duplicate` outcome over the window,
  from Prometheus `increase()`, which extrapolates (raw value 5,569.19). `Authorize` produces no
  event, so the event load was the same, but the run is not identical to the others. The script now
  prefixes ids with a random string per VU. The `.cluster.json` of 300 (A) also lacks the listener
  and Hikari timing queries, which were added after it.
- **Superseded runs, committed for completeness in
  [`load/results/superseded`](../load/results/superseded), not cited above:**
  - **The first 100-station attempt** (`20261201-021234-100st`) ran with the k6 script before the
    unique-id fix and the listener and Hikari queries were added. Its window SLI (the same
    counter-difference query) was 1.
  - **The first 600-station run** (`20261201-040949-600st`, 04:09 to 04:16 UTC):
    - Problem: the script then waited for client-side `records_lag` to reach 0. That happened while
      tens of thousands of fetched events were still unprocessed, so its `.cluster.json` was taken
      mid-drain.
    - Fix: the drain check now reads committed lag from Kafka, and the 600-station row above is the
      rerun with that check.
    - A hand evaluation of the first run
      ([`20261201-040949-600st.post-drain.json`](../load/results/superseded/20261201-040949-600st.post-drain.json))
      was also taken mid-drain, at 04:19:13 UTC. At 04:19:48 committed lag was still about 3,500.
      That evaluation gives SLI 0.0975 (23,622 of 242,068 applied events within 2 s).
    - 15,630 events were still unapplied then: gateway `ok` minus `Authorize` in the same file is
      289,828 - 32,130 = 257,698, against 242,068 applied.
    - The file's note originally said "after" the drain. That annotation was wrong and has been
      corrected; the values are unchanged.
- **The legacy summary format.** k6's `--summary-export` writes
  `"thresholds": {"p(95)<500": false}`. In this format `false` means the threshold was not crossed,
  so it passed. The `k6_exit_code` of 0 in each `.cluster.json` confirms it.
- **The window start.** The window for Prometheus queries starts at k6 start, and counter values are
  those of the last scrape (15 s interval) before it, so up to 15 s before the start can be
  included. The simulator is scaled down 20 s before k6 starts for that reason. The 1-station smoke
  has exactly 17 events (one BootNotification plus 2 × 8), which shows that nothing else was
  counted.
