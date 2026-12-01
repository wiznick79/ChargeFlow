# Performance: k6 load test on kind

Everything on this page was measured on 2026-12-01 on one laptop-class desktop and comes from the
raw files in [`load/results`](../load/results). Nothing is estimated or extrapolated. Where a number
is rounded for a table, the raw value is in the JSON file named in the same row.

## Headline

**The event-latency SLO (99 % of station events applied within 2 s) holds at 100 stations and is
at its limit at 300 stations: one of three 300-station runs fell to 86.9 % (the other two had
99.5 % and 100 %). At 600 stations it collapsed to 9.1 %.** The OCPP round trip never came close to
its threshold: p95 was at most 13 ms and every check passed in every run, so the k6
thresholds (which look only at the gateway) passed even when the SLO failed.

The first bottleneck is session-service's Kafka listener concurrency, not CPU, memory or the
machine: three listener threads, each spending about 5 ms per event, almost all of it in a database
transaction. At the failing 300-station run and at 600 stations, the three threads were busy almost
100 % of the time (2.98 of 3), while the session-service pod used at most 0.39 of its 1-CPU limit
and the whole kind node at most 2.6 of 24 host CPUs. See [First bottleneck](#first-bottleneck).

## What the test does

[`load/k6/ocpp-sessions.js`](../load/k6/ocpp-sessions.js), run by
[`scripts/load-test.ps1`](../scripts/load-test.ps1):

- One k6 virtual user = one station `CF-<1000 + VU>`, one WebSocket with subprotocol `ocpp1.6`
  (`k6/websockets` module of k6 v2.4.0).
- Per connection: `BootNotification`, then charging sessions back to back until the end of the test:
  `Authorize` (`CARD-001`), `StartTransaction`, six `MeterValues` one second apart with a rising
  `Energy.Active.Import.Register` (+50 Wh each), `StopTransaction`. That is 9 CALLs per session, 8 of
  which produce a Kafka event (`Authorize` does not).
- Scenario `ramping-vus`: 0 to N stations over 1 minute, hold N for 5 minutes (the brief's full
  length; nothing was shortened).
- Metrics: `ocpp_call_rtt_ms` (CALL sent to CALLRESULT received), `sessions_completed`. Thresholds:
  `ocpp_call_rtt_ms p(95) < 500`, `checks rate > 0.99`. A check fails on a CALLERROR, a non-Accepted
  status, a 10 s timeout or a WebSocket that does not open.
- k6 runs in Docker on the `kind` docker network and connects straight to the gateway NodePort
  (`ws://chargeflow-control-plane:30080/ocpp`), not through Docker Desktop's host port forwarding.
  This works the same on Windows and Linux.
- Only k6 drives the gateway: `load-test.ps1` scales the `station-simulator` Deployment to 0 before
  the run, waits 20 s, and scales it back to its previous replica count afterwards.
- After k6 ends, the script waits until both consumer groups (`session-service`,
  `billing-service`) have **committed** lag 0 (`kafka-consumer-groups.sh --describe` inside
  `kafka-0`). Then it waits 30 s for a final scrape and queries Prometheus over the window from k6
  start to that moment, so events applied late still count, as late.

## Environment

| | |
|---|---|
| CPU | 13th Gen Intel Core i7-13700KF, 16 cores / 24 threads |
| RAM | 95.8 GB (host) |
| OS | Windows 11 Pro 10.0.26300 |
| Docker | Docker Desktop 4.101.0, engine 29.10.1, WSL 2.7.3.0, kernel 6.6.114.1-microsoft-standard-WSL2 |
| Docker / WSL limits | no `.wslconfig`; Docker reports 24 CPUs and 46.94 GiB memory |
| kind | v0.33.0, one node `kindest/node:v1.37.0` (containerd 2.3.4), no CPU or memory limit on the node container; node capacity 24 CPU, 48068 Mi |
| k6 | `grafana/k6:2.4.0`, in a container on the same host |
| Cluster | `./scripts/kind-up.ps1 -WithObservability` with freshly built `:dev` images (commit `66e2271` plus this task's uncommitted files, none of which touch the services) |
| metrics-server | not installed in kind, so `kubectl top` is unavailable; per-pod CPU and memory come from Prometheus cAdvisor metrics (`container_cpu_usage_seconds_total`, `container_memory_working_set_bytes`, `container_cpu_cfs_*`), node and k6 container from `docker stats` every 10 s |

Chart values in effect (`deploy/helm/chargeflow/values.yaml`, `deploy/helm/chargeflow-infra/values.yaml`):

| Pod | Replicas | CPU request / limit | Memory request / limit |
|---|---|---|---|
| ocpp-gateway, session-service, billing-service, api-dashboard | 1 each | 100m / 1 | 320Mi / 640Mi (JVM heap 75 % of the limit) |
| station-simulator | 0 during the runs (1 otherwise) | 50m / 500m | 256Mi / 384Mi |
| kafka (KRaft, single broker, `ocpp.station-events` 6 partitions) | 1 | 200m / 1 | 512Mi / 1Gi |
| postgres 16 | 1 | 100m / 1 | 128Mi / 512Mi |
| redis 7 | 1 | 50m / 500m | 64Mi / 256Mi |
| Prometheus / Tempo | 1 / 1 | 100m / none, 50m / none | 400Mi / 1536Mi, 128Mi / 768Mi |

Other settings that matter: `spring.kafka.listener.concurrency: 3` in session-service and
billing-service, Hikari default pool of 10, Spring profile `dev` (so `dev.chargeflow` logs at DEBUG),
`tracing.enabled=true` with 10 % sampling, ServiceMonitor scrape interval 15 s.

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

All runs on the same cluster (installed 02:05 UTC, never redeployed, 0 pod restarts), in this order: 300 (A), 100, 300 (B),
300 (C), a first 600-station run that is not cited (see Caveats), 1 (smoke), 600.

| Stations | Run (raw files) | k6 thresholds | Checks failed | RTT p95 / p99 / max (ms) | Sessions completed (k6) | CDRs created | Gateway peak msg/s (1 m rate) | Peak sessions/min (1 m rate of StopTransaction) | Events applied | **SLI (≤ 2 s)** |
|---|---|---|---|---|---|---|---|---|---|---|
| 1 | [`20261201-042034-1st`](../load/results/20261201-042034-1st.json) | pass | 0 of 20 | 2 / 2 / 2 | 2 | 2 | 0.42 | 2.67 | 17 | 1 (17 of 17) |
| 100 | [`20261201-022852-100st`](../load/results/20261201-022852-100st.json) | pass | 0 of 48,395 | 3 / 23 / 71 | 5,355 | 5,355 | 149.7 | 1,000 | 42,940 | **1** (42,940 of 42,940) |
| 300 (A) | [`20261201-022025-300st`](../load/results/20261201-022025-300st.json) | pass | 0 of 145,230 | 13 / 27 / 93 | 16,070 | 16,070 | 448.5 | 2,993 | 128,760 | **0.9953** (128,150 of 128,760) |
| 300 (B) | [`20261201-023620-300st`](../load/results/20261201-023620-300st.json) | pass | 0 of 145,239 | 6 / 28 / 124 | 16,071 | 16,071 | 449.1 | 3,000 | 128,868 | **0.8689** (111,972 of 128,868) |
| 300 (C) | [`20261201-040205-300st`](../load/results/20261201-040205-300st.json) | pass | 0 of 145,185 | 8 / 28 / 371 | 16,065 | 16,065 | 449.8 | 2,999 | 128,820 | **1** (128,820 of 128,820) |
| 600 | [`20261201-042232-600st`](../load/results/20261201-042232-600st.json) | pass | 0 of 290,550 | 11 / 29 / 88 | 32,150 | 32,150 | 897.9 | 6,001 | 257,800 | **0.0909** (23,429 of 257,800) |

- k6 message rates averaged over the whole run (361 to 362 s, ramp and tail included): 134.1 msg/s
  sent at 100 stations, 402.3 to 403.4 at 300, 804.8 at 600 (`ws_msgs_sent`). k6 session rates over
  the same time: 14.83/s, 44.50 to 44.64/s, 89.06/s.
- "Events applied" and the SLI are exact counter differences of
  `chargeflow_session_event_latency_seconds_count` and its `le="2.0"` bucket between k6 start and the
  end of the drain, summed over the session-service pod. In every run except 300 (A), events applied
  equals gateway CALLs minus `Authorize` CALLs exactly (600: 289,950 - 32,150 = 257,800).
- CDRs created equals completed sessions in every run (`/api/stats/summary` before and after;
  `sessions.active` was the same before and after each run), so nothing was lost or dead-lettered,
  only late.
- Consumer lag. Committed lag when k6 ended was recorded only after the drain check was fixed (see
  Caveats): 0 at 1 station, **79,390** at 600 stations, which took **222 s** to drain. The
  client-side metric `kafka_consumer_fetch_manager_records_lag_max` peaked at 0 for 100 and for
  300 (A, C), at 231 for 300 (B), and at 15,082 for 600 (summed per-partition `records_lag`: 276
  and 62,441). That metric counts from the fetch position, so it under-reports lag; it is what
  the Grafana panel shows.
- Event latency quantiles from the histogram (`histogram_quantile` over the window), in seconds:
  100: p50 0.051, p95 0.096, p99 0.182; 300 (A): 0.060, 0.524, 1.745; 300 (B): 0.067, 5, 5;
  300 (C): 0.078, 0.242, 0.467; 600: 5, 5, 5. The buckets are 0.1, 0.25, 0.5, 1, 2, 5 s and +Inf, and
  "5" is the largest finite bucket bound that Prometheus returns when the quantile is above it. It
  means "more than 2 s", not a measured 5 s.

## CPU and memory per pod

Average and maximum of the 1 m CPU rate sampled every 15 s over the evaluation window (k6 start to
the end of the drain), the share of CFS periods in which the container was throttled, and the
maximum working-set memory. Values are rounded to 0.001 core, 0.1 % and 1 MiB; raw values are in the
`.cluster.json` files (`cpu_cores_avg`, `cpu_cores_max`, `cpu_throttled_ratio`,
`memory_working_set_max`).

| Pod (limit) | 100 | 300 (B, failed) | 300 (C, passed) | 600 |
|---|---|---|---|---|
| ocpp-gateway (1 CPU, 640Mi) | 0.061 / 0.095 cores, 0.0 %, 367 MiB | 0.124 / 0.175, 0.0 %, 395 | 0.101 / 0.152, 0.0 %, 398 | 0.123 / 0.254, 0.0 %, 543 |
| session-service (1, 640Mi) | 0.117 / 0.154, 0.0 %, 293 | 0.249 / 0.334, 0.0 %, 303 | 0.214 / 0.285, 0.1 %, 314 | 0.273 / 0.385, 0.0 %, 349 |
| billing-service (1, 640Mi) | 0.031 / 0.040, 0.0 %, 240 | 0.072 / 0.095, 0.1 %, 241 | 0.063 / 0.084, 0.0 %, 247 | 0.086 / 0.120, 0.0 %, 249 |
| api-dashboard (1, 640Mi) | 0.005 / 0.010, 0.0 %, 240 | 0.005 / 0.021, 0.0 %, 242 | 0.003 / 0.005, 0.0 %, 252 | 0.003 / 0.007, 0.0 %, 254 |
| kafka (1, 1Gi) | 0.237 / 0.280, 15.2 %, 648 | 0.289 / 0.343, 16.4 %, 687 | 0.257 / 0.309, 15.3 %, 801 | 0.324 / 0.436, 22.9 %, 833 |
| postgres (1, 512Mi) | 0.088 / 0.115, 0.0 %, 139 | 0.214 / 0.281, 0.3 %, 171 | 0.195 / 0.266, 0.1 %, 203 | 0.280 / 0.403, 0.2 %, 287 |
| redis (0.5, 256Mi) | 0.044 / 0.056, 0.6 %, 46 | 0.081 / 0.101, 1.0 %, 55 | 0.069 / 0.093, 0.5 %, 46 | 0.096 / 0.145, 2.2 %, 94 |

Observability pods at 600 stations: Prometheus 0.009 / 0.011 cores, 307 MiB; Grafana 0.011 / 0.013,
445 MiB; Tempo 0.013 / 0.041, 372 MiB.

Machine (`docker stats`, 100 % = one host CPU): the kind node container peaked at 109.7 % (100
stations), 192.3 % and 208.8 % (300 B and C), and 257.3 % (600), out of 2,400 %. Its memory
was 4.3 to 5.0 GiB of 46.94 GiB. The k6 container peaked at 10.3 %, 23.0 % / 23.9 % and 45.8 % CPU,
and 272 MiB at 600 stations. **The machine was not the limit.**

## First bottleneck

**Session-service's three Kafka listener threads.** Evidence, all from the `.cluster.json` files:

| | 100 | 300 (B, failed) | 300 (C, passed) | 600 |
|---|---|---|---|---|
| Listener time per record, avg (`spring_kafka_listener_seconds`) | 5.23 ms | 5.52 ms | 4.70 ms | 6.16 ms |
| DB connection held per use, avg (`hikaricp_connections_usage_seconds`) | 4.01 ms | 4.31 ms | 3.52 ms | 4.92 ms |
| Listener threads busy, peak 1 m average (of 3) | 0.77 | **2.98** | 1.94 | **2.99** |
| Hikari active max / pending max / acquire max | 3 / 0 / 0.42 ms | 3 / 0 / 0.42 ms | 3 / 0 / 0.32 ms | 3 / 0 / 0.32 ms |
| session-service CPU max (limit 1) / throttled | 0.154 / 0.0 % | 0.334 / 0.0 % | 0.285 / 0.1 % | 0.385 / 0.0 % |
| SLI | 1 | 0.8689 | 1 | 0.0909 |

- Events are processed one at a time per listener thread, and the 6 partitions of
  `ocpp.station-events` are shared by `concurrency: 3` threads. Each event costs about 5 ms of
  wall-clock time, about 4 ms of which is a Postgres transaction.
- When the peak busy-thread figure reaches 3, events queue in Kafka and the gateway-to-applied
  latency climbs past 2 s: 300 (B) and 600. When it stays below 3, the SLI holds: 100 and 300 (C).
  At 300 stations the per-event time varied between runs (4.70 to 5.52 ms), which is enough to move
  the busy figure from 1.94 to 2.98 and decide whether the run passes.
- It is not CPU: session-service never used more than 0.385 of its 1-CPU limit and was not
  throttled. It is not the connection pool: at most 3 of 10 connections were active (one per
  listener thread), nothing ever waited for one, and acquiring one took under 0.5 ms. It is not the
  gateway: RTT p95 stayed at or below 13 ms and the gateway used at most 0.254 cores.
- Next suspect, not proven: Kafka's broker was CFS-throttled in 15 to 23 % of periods in every run
  (even at 100 stations, where the SLI was 1) although its average use was at most 0.324 of its 1-CPU
  limit. Average Kafka send times stayed between 0.76 and 1.71 ms, so this did not show up as the
  limit here.

What would raise the limit (not done in this task): more listener threads (the topic has 6
partitions, so `concurrency: 6`), more session-service replicas, or less database work per event
(batching). Each is a change to measure again, not a number to assume.

## Caveats

- **One machine, one replica of everything.** k6 and the cluster share the host. These numbers say
  where this deployment breaks on this machine, not what production would do.
- **Run order and the rolling SLI.** `sli_5m_min` in the JSON is the minimum of the
  `good_ratio_5m` recording rule over the window, and that 5 m rule also covers up to 5 minutes
  before the window. After a loaded run it carries that run's bad events into the next window. The
  100-station run shows 0.9715 there because it started 2.5 minutes after run 300 (A) ended. The
  smoke shows 0 because it followed the first 600-station run (see below). The
  SLI column above is computed from counter differences inside the window only and is not affected.
- **300 (A) ran with an earlier version of the k6 script.** Unique ids restarted at 1 in every k6
  run. The gateway remembers replies per station, unique id and payload, so 5,569 identical
  `Authorize` CALLs whose ids had been used before were answered from the reply cache (`duplicate`)
  instead of being processed. `Authorize` produces no event, so the event load was the same, but the
  run is not identical to the others. The script now prefixes ids with a random string per VU. Its
  `.cluster.json` also lacks the listener and Hikari timing queries, which were added after it.
- **The first 600-station run is not cited.** The script then waited for client-side `records_lag`
  to reach 0, which happened while about 79 thousand fetched events were still unprocessed, so its
  Prometheus numbers were taken mid-drain. The drain check now reads committed lag from Kafka, and
  the 600-station row is the rerun with that check. The first run (04:09 to 04:16 UTC, between
  300 (C) and the smoke) showed the same picture: evaluated by hand while about 15,600 of its events
  were still unapplied, its SLI was 0.0976 (23,622 of 242,068 applied events within 2 s).
- **An earlier 100-station attempt** with the first script version had SLI 1 and was replaced by
  the 100-station row above; its raw output is not committed.
- k6's `--summary-export` writes `"thresholds": {"p(95)<500": false}`. In this legacy format `false`
  means the threshold was not crossed, so it passed. The `k6_exit_code` of 0 in each `.cluster.json`
  confirms it.
- The window for Prometheus queries starts at k6 start, and counter values are those of the last
  scrape (15 s interval) before it, so up to 15 s before the start can be included. The simulator is
  scaled down 20 s before k6 starts for that reason. The 1-station smoke has exactly 17 events (one
  BootNotification plus 2 x 8), which shows that nothing else was counted.
