# ChargeFlow Phase 2 Implementation Plan (containers, Kubernetes, observability)

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Run the existing five services (plus simulator) as container images on a local Kubernetes cluster, observe them with metrics, traces and one SLO, and publish load-test numbers.

**Architecture:** Phase 1 code stays as is except for small, tested additions (latency timer, Prometheus and tracing config, a consumer failure policy). Everything else is new packaging: one parameterized Dockerfile, two Helm charts (infra and apps), observability values and rules, CI workflows and a k6 script.

**Tech Stack:** Docker multi-stage with Spring Boot layered jars, Helm 3, kind, Micrometer + Prometheus, Micrometer Tracing (OTel bridge, OTLP) + Grafana Tempo, kube-prometheus-stack, Trivy, GitHub Actions, k6.

**Spec:** `PROJECT_BRIEF.md` section 12 (Phase 2 bullet) and `docs/architecture.md` section "Known limits and where Phase 2 picks up". There is no separate Phase 2 spec; the decisions below are this plan's reading of those two and need your confirmation.

## Decisions to confirm before execution

1. **kind** (not k3s) as the local cluster. Same Helm charts work on k3s; kind runs in CI with `helm/kind-action`.
2. **Kafka, Postgres, Redis run in-cluster** as minimal StatefulSets in our own `chargeflow-infra` chart (same images as docker-compose). Not Bitnami charts (images moved behind a paywall in 2025).
3. **Third-party charts allowed by ADR:** `kube-prometheus-stack` (Prometheus, Grafana, operator CRDs) and Grafana `tempo` (single binary). Services export OTLP straight to Tempo; no OpenTelemetry Collector (YAGNI, noted in the ADR).
4. **One SLO:** 99% of station events are applied by session-service within 2 s of the gateway receiving them (`now - receivedAt`), 28-day window.
5. **Dev seed data stays on** in the cluster (`SPRING_PROFILES_ACTIVE=dev`, so cards and the tariff exist). Configurable in chart values; a production profile is Phase 3.
6. **Scripts are PowerShell** like `scripts/demo.ps1`; GitHub's ubuntu runners ship `pwsh`, so CI reuses them.
7. **Out of this plan:** retention jobs for `processed_event`/`outbox`, authentication, and the Redis transaction-id counter issue (see "Not in this plan").

## Global Constraints

- Java 21, Spring Boot 3.5.16 (parent POM), Maven multi-module; keep versions consistent, let the Boot BOM manage Micrometer/OTel versions.
- No library beyond `PROJECT_BRIEF.md` section 2 without an ADR in `docs/adr/` (next number: 0006).
- No secrets in the repo; configuration through `application.yml` and environment variables; no Lombok.
- Services stay stateless; Actuator probes at `/actuator/health/liveness` and `/actuator/health/readiness`.
- Conventional commits; end every commit message with `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`.
- Each task ends green: `mvn -B verify` (unit + Testcontainers + e2e) and its own verification command.
- Money, topic names, event schemas and OCPP behavior do not change in this plan.
- Tools not installed on this machine: `kind`, `helm`, `k6`. Docker and kubectl are. Run `helm`, `kubeconform`, `promtool` and `k6` through their official Docker images where possible (commands below), install `kind` with `winget install Kubernetes.kind`.

## Review Focus

Inputs and conditions the brief implies but no milestone names, most likely to bite first:

1. **Rolling restart under load** loses or duplicates sessions: restarting `session-service` or `ocpp-gateway` while the simulator runs must end with CDR count equal to completed sessions (Task 5 smoke test).
2. **Boot order:** apps start before Kafka/Postgres are ready. Expected: readiness stays false and the pod retries, no restart storm (Task 5 test installs apps first).
3. **Latency metric correctness:** a station clock ahead of the gateway gives a negative latency, and per-station tags would explode Prometheus cardinality (Task 2 tests).
4. **Read-only root filesystem and non-root user:** Spring/Tomcat need `/tmp`; the pod must start with `readOnlyRootFilesystem: true` (Task 5 smoke test).
5. **Transient vs permanent failures:** a database outage must not dead-letter good events, and an unclassified bug must not block a partition forever (Task 4 tests).

---

## File structure

| Path | Responsibility |
|---|---|
| `docker/service.Dockerfile` | One parameterized multi-stage build for every service (`--build-arg MODULE=`) |
| `docker-compose.yml` (modify) | New `apps` profile that runs the images next to the infra |
| `session-service/.../processing/EventLatency.java` | Records the event-to-session latency timer |
| `{session,billing}-service/.../config/ConsumerErrorHandling.java` | Transient vs poison failure policy |
| `deploy/kind/kind-config.yaml` | Cluster definition with host port mappings |
| `deploy/helm/chargeflow-infra/` | Kafka (KRaft), Postgres, Redis, topic init Job |
| `deploy/helm/chargeflow/` | One chart, one Deployment/Service/ConfigMap per entry in `values.yaml: services` |
| `deploy/helm/chargeflow/files/slo-rules.yaml` | Prometheus recording and alert rules for the SLO |
| `deploy/helm/chargeflow/files/slo-rules.test.yaml` | `promtool test rules` unit test for them |
| `deploy/observability/` | Values for kube-prometheus-stack and Tempo, Grafana dashboard JSON |
| `scripts/kind-up.ps1`, `kind-down.ps1`, `kind-smoke.ps1`, `load-test.ps1` | Cluster lifecycle, smoke test, load test |
| `load/k6/ocpp-sessions.js` | k6 script simulating stations over OCPP/WebSocket |
| `.github/workflows/images.yml` | Image build, Trivy scan, chart lint, kind smoke |
| `docs/adr/0006..0009`, `docs/performance.md` | Decisions and published numbers |

---

### Task 1: Container images and compose `apps` profile

**Files:**
- Create: `docker/service.Dockerfile`, `.dockerignore`
- Modify: `docker-compose.yml`, `README.md`
- Create: `docs/adr/0006-container-images.md`

**Interfaces:**
- Produces: image names `chargeflow/<module>:dev` for `ocpp-gateway`, `session-service`, `billing-service`, `api-dashboard`, `station-simulator`; each listens on its existing port (8080, 8082, 8083, 8084, 8081) and honors the env vars already in the `application.yml` files (`KAFKA_BOOTSTRAP_SERVERS`, `REDIS_HOST`, `DB_URL`, `DB_USER`, `DB_PASSWORD`, `GATEWAY_URL`, `SPRING_PROFILES_ACTIVE`).

- [ ] **Step 1: Write the verification script first.** Create `scripts/image-smoke.ps1 -Module <name>`: builds the image, runs it with `docker run`, polls `http://localhost:<port>/actuator/health/liveness` until `{"status":"UP"}` (60 s timeout) and removes the container. Liveness (not readiness) so no dependencies are needed.
- [ ] **Step 2: Run it for `session-service`.** Expected: FAIL, `docker/service.Dockerfile` not found.
- [ ] **Step 3: Write `docker/service.Dockerfile`.** Stage `build`: `maven:3.9-eclipse-temurin-21`, copy poms then sources, `mvn -B -ntp -pl ${MODULE} -am package -DskipTests -DskipITs` with a BuildKit cache mount on `/root/.m2`, then extract layers with `java -Djarmode=tools -jar app.jar extract --layers --destination /extracted` (Boot 3.3+ jarmode, not the old `layertools`). Stage `run`: `eclipse-temurin:21-jre-alpine`, non-root user `chargeflow` (uid 10001), copy the four layers in dependency-to-application order, `EXPOSE ${PORT}`, `ENTRYPOINT ["java","-XX:MaxRAMPercentage=75","-jar","application.jar"]` (layers extract to an unpacked `application.jar` launcher) and `HEALTHCHECK` is omitted (Kubernetes owns probes). `.dockerignore` excludes `**/target`, `.git`, `docs`, `load`.
- [ ] **Step 4: Run `scripts/image-smoke.ps1` for each of the five modules.** Expected: five "UP" lines. If a module needs Kafka at startup to stay alive, start `docker compose up -d` first and pass `-WithInfra`.
- [ ] **Step 5: Add compose profile `apps`.** One service per module built from `docker/service.Dockerfile`, `depends_on` the healthy infra, env pointing at `kafka:19092`, `postgres`, `redis`, `SPRING_PROFILES_ACTIVE=dev`, `DB_PASSWORD=chargeflow`, simulator `GATEWAY_URL=ws://ocpp-gateway:8080/ocpp`. Verify: `docker compose --profile apps up -d --build`, then `curl http://localhost:8084/api/stats/summary` returns `sessionCount` > 0 within two minutes. Document in README under Quick start.
- [ ] **Step 6: Write ADR 0006** (one Dockerfile for all modules, layered extraction, JRE-alpine non-root, build inside Docker so CI and laptop agree; trade-off: slower cold build, mitigated by cache mounts).
- [ ] **Step 7: Commit** `feat: add container images and compose apps profile`.

---

### Task 2: Prometheus endpoint and the event-to-session latency SLI

**Files:**
- Create: `session-service/src/main/java/dev/chargeflow/session/processing/EventLatency.java`
- Test: `session-service/src/test/java/dev/chargeflow/session/processing/EventLatencyTest.java`
- Modify: `StationEventProcessor.java`, `SessionConfig.java`, `session-service/src/test/.../SessionServiceIT.java`
- Modify: the `pom.xml` and `application.yml` of all five services; one existing IT per service (gateway, session, billing, api-dashboard; simulator test class `StationSimulatorApplicationTest`)

**Interfaces:**
- Produces: `public EventLatency(MeterRegistry registry, Clock clock)`; `public void record(StationEvent event)`. Timer name `chargeflow.session.event.latency`, no tags, service-level-objective buckets 100 ms, 250 ms, 500 ms, 1 s, 2 s, 5 s. Prometheus names: `chargeflow_session_event_latency_seconds_bucket{le="2.0"}` and `_count`.
- Consumes: `StationEvent.receivedAt()`.

- [ ] **Step 1: Write failing `EventLatencyTest`** using `SimpleMeterRegistry` and `Clock.fixed`:
  - `recordsNowMinusReceivedAt`: event received 1.5 s before the clock → timer count 1, `histogramSnapshot` count at 2 s bucket = 1, at 1 s = 0.
  - `negativeLatencyFromSkewedClockIsRecordedAsZero`: event received 3 s in the future → count 1, total time 0, no exception.
  - `timerHasNoTags`: `registry.find("chargeflow.session.event.latency").timer().getId().getTags()` is empty (cardinality guard).
- [ ] **Step 2: Run** `mvn -pl session-service test -Dtest=EventLatencyTest`. Expected: FAIL, class missing.
- [ ] **Step 3: Implement `EventLatency`** with `Timer.builder(...).serviceLevelObjectives(...)`, clamping negative durations to `Duration.ZERO`. Register the bean in `SessionConfig` (needs a `Clock` bean; add `Clock.systemUTC()` there as the gateway does).
- [ ] **Step 4: Run the test.** Expected: 3 PASS.
- [ ] **Step 5: Write failing assertions in `SessionServiceIT`:** after sending one new event the timer count is 1; after sending the same event id again it is still 1 (duplicates and replays are not measured).
- [ ] **Step 6: Wire `StationEventProcessor.handle`:** call `latency.record(event)` right after the commit succeeds and only when `result.duplicate()` is false (constructor gains an `EventLatency` parameter; update `SessionConfig` and any test constructing the processor).
- [ ] **Step 7: Add `micrometer-registry-prometheus`** (runtime) to all five service poms; in each `application.yml` change `management.endpoints.web.exposure.include` to `health,info,metrics,prometheus` and add `management.metrics.tags.application: ${spring.application.name}`. Add a test per service asserting `GET /actuator/prometheus` is 200 and contains: gateway `chargeflow_gateway_stations_connected`, session `chargeflow_session_event_latency_seconds_bucket`, billing and api-dashboard `jvm_memory_used_bytes`, simulator `jvm_memory_used_bytes`.
- [ ] **Step 8: Run** `mvn -B verify`. Expected: green.
- [ ] **Step 9: Commit** `feat: expose Prometheus metrics and event-to-session latency timer`.

---

### Task 3: Distributed tracing across Kafka

**Files:**
- Modify: poms and `application.yml` of gateway, session-service, billing-service, api-dashboard
- Test: `session-service/src/test/java/dev/chargeflow/session/TracePropagationIT.java`
- Create: `docs/adr/0007-observability-stack.md`

**Interfaces:**
- Produces: spans exported over OTLP/HTTP to `${OTEL_EXPORTER_OTLP_TRACES_ENDPOINT}`; the W3C `traceparent` header travels on Kafka records; log lines carry `traceId`/`spanId`.

- [ ] **Step 1: Write failing `TracePropagationIT`** (session-service, existing Testcontainers Kafka setup, sampling probability 1.0, an `InMemorySpanExporter` bean from `opentelemetry-sdk-testing`, test scope): publish a valid `StationHeartbeat` to `ocpp.station-events` with header `traceparent: 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01`; await a finished span whose trace id equals `4bf92f3577b34da6a3ce929d0e0e4736`.
- [ ] **Step 2: Run** `mvn -pl session-service verify -Dit.test=TracePropagationIT`. Expected: FAIL, no span.
- [ ] **Step 3: Add dependencies** `micrometer-tracing-bridge-otel` and `opentelemetry-exporter-otlp` to the four services; set `spring.kafka.template.observation-enabled: true` and `spring.kafka.listener.observation-enabled: true`; `management.tracing.sampling.probability: ${TRACING_SAMPLING:0.1}`; `management.otlp.tracing.endpoint: ${OTEL_EXPORTER_OTLP_TRACES_ENDPOINT:http://localhost:4318/v1/traces}`; exporter off unless `TRACING_ENABLED=true` (verify the exact `management.otlp.tracing.export.enabled` property name against the Boot 3.5 reference, so local runs without a collector stay quiet). Add `logging.pattern.correlation` with trace and span ids.
- [ ] **Step 4: Run the IT.** Expected: PASS. Then `mvn -B verify`, green.
- [ ] **Step 5: Write ADR 0007** (Micrometer Tracing over the OTel Java agent: no agent in the image, virtual-thread friendly; Tempo as backend; no collector; kube-prometheus-stack for metrics; SLO definition from "Decisions" item 4).
- [ ] **Step 6: Commit** `feat: add OTLP tracing with Kafka context propagation`.

---

### Task 4: Pause consumers on transient outages instead of dead-lettering

Closes the trade-off recorded in `docs/architecture.md` ("Failure policy and the dead-letter topics").

**Files:**
- Create: `session-service/src/main/java/dev/chargeflow/session/config/ConsumerErrorHandling.java` and the same class under `billing-service/.../billing/config/`
- Test: `ConsumerErrorHandlingTest` in each service; one new case in `SessionServiceIT` and `BillingServiceIT`
- Modify: `SessionConfig.errorHandler`, `BillingConfig`'s equivalent, both `application.yml`
- Create: `docs/adr/0008-consumer-failure-policy.md`; update `docs/architecture.md`

**Interfaces:**
- Produces: `static boolean isTransient(Throwable t)` (true if the cause chain contains `TransientDataAccessException`, `DataAccessResourceFailureException`, `CannotCreateTransactionException`, Kafka `TimeoutException` or the module's publish-failure exception) and `static DefaultErrorHandler create(KafkaTemplate<String,String> template, Duration poisonRetryWindow)`.
- Property: `chargeflow.<session|billing>.retry.max-elapsed` (default `32s`), the retry window for everything that is not transient.

- [ ] **Step 1: Write failing `ConsumerErrorHandlingTest`:**
  - `databaseOutageIsTransient`: `DataAccessResourceFailureException` → true, also when wrapped in `ListenerExecutionFailedException`.
  - `poisonEventIsNotTransient`: `PoisonEventException` → false.
  - `unclassifiedExceptionIsNotTransient`: `IllegalStateException` → false (bounded retries then dead letter, so a bug cannot block a partition forever).
- [ ] **Step 2: Run, expect FAIL.** Implement `isTransient`; run, expect PASS.
- [ ] **Step 3: Write failing `SessionServiceIT.outageLongerThanRetryWindowDoesNotDeadLetter`:** set `chargeflow.session.retry.max-elapsed=2s`; pause the Postgres container (`getDockerClient().pauseContainerCmd`) for 6 s; send one `TransactionStarted`; unpause; await the session row; assert nothing arrived on `ocpp.station-events.dlt` (use the module's `TopicProbe`). Same shape for billing with a `SessionCompleted` and one CDR.
- [ ] **Step 4: Implement `create`:** `DefaultErrorHandler` with the existing dead-letter recoverer and `-1` partition rule; `setBackOffFunction` returns an unbounded `ExponentialBackOff(500ms, x2, max interval 30s)` for transient errors and `null` (default back-off, `maxElapsedTime = poisonRetryWindow`) otherwise; `setBackOffHandler(new ContainerPausingBackOffHandler(new DefaultBackOffHandler()))` so the container pauses polling during back-off; keep `addNotRetryableExceptions(PoisonEventException.class)` (billing also `NoApplicableTariffException`). Replace the inline handler in both configs.
- [ ] **Step 5: Run** both ITs, then `mvn -B verify`. Expected: green.
- [ ] **Step 6: Write ADR 0008; edit `docs/architecture.md`** failure-policy section and the "What happens when something is down" row for Postgres (events wait, nothing dead-letters).
- [ ] **Step 7: Commit** `feat: pause consumers during transient outages instead of dead-lettering`.

---

### Task 5: Helm charts and kind cluster

**Files:**
- Create: `deploy/kind/kind-config.yaml`, `deploy/helm/chargeflow-infra/**`, `deploy/helm/chargeflow/**`
- Create: `scripts/kind-up.ps1`, `scripts/kind-down.ps1`, `scripts/kind-smoke.ps1`
- Create: `docs/adr/0009-kubernetes-packaging.md`; modify `README.md`

**Interfaces:**
- Produces: `scripts/kind-up.ps1` creates cluster `chargeflow`, builds the five images (Task 1), `kind load`s them, installs `chargeflow-infra` then `chargeflow`. Host ports: `8080` gateway (WebSocket), `8084` api-dashboard.
- `chargeflow` chart values: `services.<name>.{image, port, env, resources, replicas}`, `global.springProfiles` (default `dev`), `simulator.enabled` (default true), `metrics.serviceMonitor.enabled` (default false, used in Task 6), `db.existingSecret` (default `chargeflow-db`).

- [ ] **Step 1: Write `scripts/kind-smoke.ps1` first.** It waits for `kubectl rollout status` of every Deployment (3 min), polls `http://localhost:8084/api/stats/summary` until `sessionCount >= 3`, then runs the restart test: `kubectl rollout restart deployment/session-service` and `deployment/ocpp-gateway` while the simulator runs, waits for rollouts, stops the simulator (`scale --replicas=0`), waits until `sessionCount` stops changing, and asserts the number of CDRs from `/api/cdrs` equals `sessionCount`. Prints PASS/FAIL, non-zero exit on failure.
- [ ] **Step 2: Run it.** Expected: FAIL, no cluster.
- [ ] **Step 3: Write `chargeflow-infra`:** StatefulSets with PVCs for Postgres (creates schemas `session` and `billing` through an init ConfigMap) and Redis (`--appendonly yes`), single-node KRaft Kafka (same env as `docker-compose.yml`, advertised listener `kafka:19092`), a post-install Job creating the topics with the exact partitions from compose. Services get DNS names `kafka`, `postgres`, `redis`.
- [ ] **Step 4: Write `chargeflow`:** `templates/_service.tpl` plus one range over `.Values.services` producing Deployment, Service and ConfigMap. Every container: probes on `/actuator/health/liveness` and `/readiness` with a `startupProbe`; `securityContext` non-root, `readOnlyRootFilesystem: true`, `allowPrivilegeEscalation: false`, drop all capabilities, `emptyDir` on `/tmp`; resource requests and limits; `server.shutdown=graceful` with `terminationGracePeriodSeconds: 45` and a 5 s `preStop` sleep on the gateway; `DB_PASSWORD` from the Secret. Secret `chargeflow-db` created by the chart only when `db.existingSecret` is empty, with a dev default documented as demo-only.
- [ ] **Step 5: Add `scripts/kind-up.ps1` and `kind-down.ps1`;** `deploy/kind/kind-config.yaml` maps host 8080 and 8084 to NodePorts 30080 and 30084.
- [ ] **Step 6: Lint:** `docker run --rm -v ${PWD}/deploy:/d alpine/helm lint /d/helm/chargeflow /d/helm/chargeflow-infra` and `helm template ... | docker run -i ghcr.io/yannh/kubeconform -strict -summary`. Expected: no errors.
- [ ] **Step 7: Boot-order check (Review Focus 2):** `helm install chargeflow` before `chargeflow-infra`, assert pods are `Running` but not ready and `RESTARTS` stays below 3 after two minutes, then install infra and run `kind-smoke.ps1`. Expected: PASS, including the rolling-restart assertion (Review Focus 1) and the read-only filesystem (Review Focus 4).
- [ ] **Step 8: Write ADR 0009; README section "Run on Kubernetes (kind)"** with prerequisites and the three commands.
- [ ] **Step 9: Commit** `feat: add Helm charts and kind deployment`.

---

### Task 6: Observability stack and SLO rules

**Files:**
- Create: `deploy/observability/kube-prometheus-stack.values.yaml`, `deploy/observability/tempo.values.yaml`, `deploy/observability/dashboards/chargeflow-slo.json`
- Create: `deploy/helm/chargeflow/files/slo-rules.yaml`, `deploy/helm/chargeflow/files/slo-rules.test.yaml`
- Create: `deploy/helm/chargeflow/templates/servicemonitor.yaml`, `prometheusrule.yaml`, `dashboard-configmap.yaml`
- Modify: `scripts/kind-up.ps1` (`-WithObservability` switch), `README.md`

**Interfaces:**
- Consumes: Task 2 metric names; Task 3 OTLP env var, set per service in the chart to `http://tempo.observability:4318/v1/traces` with `TRACING_ENABLED=true` when observability is on.
- Produces: recording rule `chargeflow:session_event_latency:good_ratio_5m` = `sum(rate(chargeflow_session_event_latency_seconds_bucket{le="2.0"}[5m])) / sum(rate(chargeflow_session_event_latency_seconds_count[5m]))`, the same for `1h` and `28d`; alert `EventLatencySLOFastBurn` (error rate above 14.4 times the 1 % budget on both the 5 m and 1 h windows, 2 m `for`, severity `page`); Grafana dashboard with SLI, error-budget remaining, p95 latency, consumer lag, gateway connected stations and messages by outcome; Tempo as a Grafana datasource.

- [ ] **Step 1: Write failing `slo-rules.test.yaml`** (`promtool test rules`): series where 100 % of events fall in `le="2.0"` → `good_ratio_5m == 1` and no alert; series where 90 % do for 10 minutes → `good_ratio_5m == 0.9` and `EventLatencySLOFastBurn` firing at 12 m.
- [ ] **Step 2: Run** `docker run --rm -v ${PWD}/deploy/helm/chargeflow/files:/r --entrypoint promtool prom/prometheus test rules /r/slo-rules.test.yaml`. Expected: FAIL, rules file missing.
- [ ] **Step 3: Write `slo-rules.yaml`;** rerun the test, expect PASS; also `promtool check rules`.
- [ ] **Step 4: Write the three templates,** each behind `metrics.serviceMonitor.enabled`: ServiceMonitor selecting all chargeflow Services on `/actuator/prometheus`; PrometheusRule wrapping `{{ .Files.Get "files/slo-rules.yaml" }}`; dashboard ConfigMap labelled `grafana_dashboard: "1"`.
- [ ] **Step 5: Extend `kind-up.ps1 -WithObservability`:** install `kube-prometheus-stack` and `tempo` (versions pinned in the script) into namespace `observability`, then the apps with `metrics.serviceMonitor.enabled=true`. Grafana exposed on host port 3000.
- [ ] **Step 6: Verify live:** after `kind-up.ps1 -WithObservability` and two minutes of simulator traffic: Prometheus target page shows all services UP (`kubectl -n observability port-forward svc/...-prometheus 9090` then `curl localhost:9090/api/v1/query?query=chargeflow:session_event_latency:good_ratio_5m` returns a value above 0.99); Grafana dashboard loads with data; a Tempo search shows a trace crossing gateway, session-service and billing-service. Record screenshots in `docs/images/`.
- [ ] **Step 7: Commit** `feat: add Prometheus, Grafana and Tempo with event-latency SLO`.

---

### Task 7: CI for images, charts and the cluster smoke test

**Files:**
- Create: `.github/workflows/images.yml`
- Modify: `.github/workflows/ci.yml` only if job names collide; `README.md` (badges)

**Interfaces:**
- Consumes: Task 1 Dockerfile, Task 5 charts and `scripts/kind-smoke.ps1`, Task 6 rule test.
- Produces: images `ghcr.io/<owner>/chargeflow-<module>:<sha>` and `:main` pushed from `main` only.

- [ ] **Step 1: Write the workflow** (pin every action to its current major, as the last CI commit did). Jobs: `images` (matrix of the five modules plus simulator; `docker/setup-buildx-action`, `docker/build-push-action` with `cache-from/to: gha` and `load: true`, then `aquasecurity/trivy-action` with `severity: HIGH,CRITICAL`, `ignore-unfixed: true`, `exit-code: 1`, then push to GHCR only when `github.ref == 'refs/heads/main'`, with `packages: write` scoped to that job); `charts` (helm lint, helm template piped to kubeconform, `promtool check rules` and `test rules`); `kind-smoke` (needs `images`, `helm/kind-action`, build images locally, `pwsh scripts/kind-smoke.ps1`, upload `kubectl logs` as artifact on failure).
- [ ] **Step 2: Prove the scan fails when it should.** On a throwaway branch pin the run image to an old tag known to carry a HIGH CVE; expect the job red. Revert.
- [ ] **Step 3: Open the PR and confirm all three jobs are green** and the push step is skipped on the PR.
- [ ] **Step 4: Commit** `ci: build and scan images, lint charts and run kind smoke test`.

---

### Task 8: k6 load test and published numbers

**Files:**
- Create: `load/k6/ocpp-sessions.js`, `scripts/load-test.ps1`, `docs/performance.md`
- Modify: `README.md`, `docs/architecture.md` (deployment diagram in Mermaid, SLO section, refresh "Known limits")

**Interfaces:**
- Consumes: gateway at `ws://localhost:8080/ocpp/CF-<n>` (station id must match `CF-[0-9]{3,}`), cards `CARD-001..003`, Prometheus from Task 6.
- Produces: `scripts/load-test.ps1 -Stations <n> -Duration <t>` runs `grafana/k6` in Docker, writes `load/results/<timestamp>.json`, then queries Prometheus for the SLI and consumer lag over the test window.

- [ ] **Step 1: Write the script's check first:** `scripts/load-test.ps1 -Stations 1 -Duration 20s` must exit 0. Expected now: FAIL, script missing.
- [ ] **Step 2: Write `ocpp-sessions.js`.** One VU = one station `CF-{1000+__VU}` using the `k6/websockets` module (verify against the installed k6 version) with subprotocol `ocpp1.6`: BootNotification, Authorize `CARD-001`, StartTransaction, six MeterValues one second apart with rising `Energy.Active.Import.Register`, StopTransaction, loop. Custom `Trend` `ocpp_call_rtt_ms` per CALL, `Counter` `sessions_completed`. Scenario `ramping-vus`: 0 to the `-Stations` value over one minute, hold five minutes. Thresholds: `ocpp_call_rtt_ms: p(95)<500`, `checks: rate>0.99`.
- [ ] **Step 3: Write `load-test.ps1`** (`docker run --rm -i grafana/k6 run --summary-export ... -e STATIONS=... host.docker.internal`).
- [ ] **Step 4: Run the 1-station smoke.** Expected: PASS, thresholds green.
- [ ] **Step 5: Run the real test** on the kind cluster with observability on: 100, 300, 600 stations (stop when the SLI drops below 0.99 or RTT threshold breaks; that point is the headline number).
- [ ] **Step 6: Write `docs/performance.md` from the real output only:** hardware and kind resource limits, chart values, per-step sessions per minute, messages per second, p95 RTT, SLI, consumer lag, CPU and memory per pod, the first bottleneck found and why. No estimated or rounded-up numbers; link the raw JSON.
- [ ] **Step 7: Update README Phase 2 status and `docs/architecture.md`** (Mermaid deployment diagram, SLO definition, shorter "Known limits"); mark P2 milestones in the status line.
- [ ] **Step 8: Commit** `feat: add k6 load test and publish results`.

---

## Not in this plan

- **Transaction-id counter in Redis:** the Redis AOF in `chargeflow-infra` makes loss unlikely but not impossible. The real fix (session-service raises the counter to the database maximum at startup, gateway refuses to issue ids while the key is missing) is a separate small task; it needs your call because it makes the gateway depend on session-service for first boot.
- **Retention for `processed_event` and published `outbox` rows:** not in the brief's Phase 2 list.
- **Authentication, OCPI, cards, Terraform, ArgoCD:** Phase 3.

## Self-review notes

- Brief Phase 2 coverage: Dockerfiles (1), Helm charts (5), k3s/kind (5), Micrometer + OTel + Prometheus + Grafana + one SLO (2, 3, 6), GitHub Actions image build and scan (7), k6 with published numbers (8). Architecture doc's Phase 2 items: consumer pause (4), Prometheus/Grafana/tracing/probes (2, 3, 5, 6).
- Names checked across tasks: `EventLatency`, timer `chargeflow.session.event.latency`, Prometheus `chargeflow_session_event_latency_seconds_*`, `chargeflow:session_event_latency:good_ratio_5m`, `ConsumerErrorHandling.isTransient/create`, `metrics.serviceMonitor.enabled`, `-WithObservability`.
- Risks I could not verify from here: exact property name for OTLP export toggle (Task 3), `ContainerPausingBackOffHandler` availability in the spring-kafka version Boot 3.5.16 manages (Task 4, fallback: `DefaultErrorHandler` with `setSeekAfterError(true)` and a `MessageListenerContainer.pause()` call in the back-off handler), and the `k6/websockets` module name (Task 8).
