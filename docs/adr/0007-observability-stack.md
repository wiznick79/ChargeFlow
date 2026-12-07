# ADR 0007: Observability stack

- Status: Accepted
- Date: 2026-11-30

## Context

Phase 2 runs the services on Kubernetes. An event travels gateway, Kafka, session-service, Kafka,
billing-service, so a problem is rarely visible in one process. We need metrics to alert on, traces to
follow one event across the Kafka hops, and one service level objective (SLO) that says whether the
pipeline is healthy. The cluster is a laptop-sized local one: the stack must be small.

## Decision

1. **Tracing with Micrometer Tracing and its OpenTelemetry bridge, not the OTel Java agent.**
   `micrometer-tracing-bridge-otel` and `opentelemetry-exporter-otlp` are plain dependencies managed by
   the Spring Boot BOM. There is no agent jar in the image and no `-javaagent` flag, startup stays
   unchanged, and the instrumentation is Spring's own observation API, which works with virtual threads
   (the services run with `spring.threads.virtual.enabled`). Kafka producer and listener observation is
   switched on (`spring.kafka.template.observation-enabled`, `spring.kafka.listener.observation-enabled`),
   so the W3C `traceparent` header travels on every record and a consumer span continues the producer's
   trace. `TracePropagationIT` proves it with an in-memory span exporter.
2. **Export is off by default.** Spans leave the process over OTLP/HTTP only when `TRACING_ENABLED=true`
   (`management.tracing.export.otlp.enabled`), to `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`
   (`management.opentelemetry.tracing.export.otlp.endpoint`; Boot 3.5 called these `management.otlp.tracing.*`). The sampling
   probability is `TRACING_SAMPLING` (default 0.1). Local runs and tests need no collector and log no
   export errors. Log lines carry `[application,traceId,spanId]` through `logging.pattern.correlation`.
3. **Tempo as the trace backend, with no OpenTelemetry Collector.** Services send OTLP straight to
   Tempo's OTLP/HTTP receiver. A collector would add a component for batching, retries and routing that
   one backend and one exporter do not need yet.
4. **kube-prometheus-stack for metrics.** It brings Prometheus, Alertmanager and Grafana with the
   operator CRDs (`ServiceMonitor`, `PrometheusRule`), so scraping and rules are declared next to the
   workloads. Services expose `/actuator/prometheus` (ADR 0006 and Phase 2 task 2).
5. **One SLO:** 99% of station events are applied by session-service within 2 s of the gateway
   receiving them (`now - receivedAt`, timer `chargeflow.session.event.latency`), over a 28-day window.
   Alerting uses multiwindow burn rate on that ratio.

## Consequences

- Positive: no agent to version or mount; tracing is configuration plus two dependencies; one SLI is
  measured in the code path that matters; a trace can be followed from the gateway through Kafka to
  billing in Grafana.
- Negative: only what Spring instruments is traced (HTTP and Kafka; JDBC calls get no spans); the OTel agent would
  cover more libraries automatically. Sampling at 10% means a given slow event may have no trace.
- Negative: Tempo and kube-prometheus-stack are heavy for a laptop cluster; resource requests are kept
  small in the values files and the stack is optional for plain `docker compose`.
- Neutral: adding a collector later only changes `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`.
