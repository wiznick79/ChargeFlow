# ADR 0009: Kubernetes packaging

- Status: Accepted
- Date: 2026-11-30

## Context

Phase 2 runs ChargeFlow on Kubernetes as well as on Docker Compose. The goal is a local cluster that
anyone with Docker can start with one command and that exercises what compose does not: rolling
restarts, probes, resource limits, hardened containers and services that start before their
infrastructure. It is a development and demonstration target, not a production deployment; the
packaging should still be the shape a production chart would grow from.

Questions to settle: which local Kubernetes, where Kafka/Postgres/Redis come from, how the five
services are templated, which configuration the cluster runs with, and how far the containers are
locked down.

## Decision

1. **kind, not k3s/k3d or minikube.** kind runs a conformant upstream Kubernetes inside one Docker
   container, so the only prerequisite is the Docker Desktop that compose already needs; it is a
   single binary (`winget install Kubernetes.kind`), it is what most CI systems use for chart tests,
   and `kind load docker-image` puts the locally built `chargeflow/<module>:dev` images on the node
   without a registry. k3s is lighter but swaps in its own components (Traefik, local-path, SQLite
   datastore), which makes it less representative; minikube needs a VM driver or more setup on
   Windows. `deploy/kind/kind-config.yaml` maps host ports 8080 (gateway WebSocket) and 8084 (API and
   dashboard) to NodePorts 30080 and 30084, so the cluster is reached on the same URLs as compose.
2. **Our own small infra chart instead of the Bitnami charts.** `deploy/helm/chargeflow-infra` holds a
   single-node KRaft Kafka, Postgres 16 and Redis 7, each a StatefulSet with a PVC, plus a
   post-install/post-upgrade Job that creates the topics with the partition counts of
   `docker-compose.yml`. The Bitnami charts are built for production topologies, carry hundreds of
   values, and Bitnami cut back its free image catalogue in 2025, so depending on them for a demo is a
   liability. Ours is about 250 lines, uses the same upstream images as compose and the same Kafka
   settings (minus the host listener), and keeps the Service names `kafka`, `postgres` and `redis`, so
   the applications use the same host names everywhere. Production would use a managed database and
   broker (or an operator such as Strimzi) and drop this chart.
3. **One application chart that ranges over the services.** `deploy/helm/chargeflow` has a single
   `templates/_service.tpl` that renders a ConfigMap, Deployment and Service for every entry of
   `.Values.services` (`image`, `port`, `env`, `resources`, `replicas`, optional `nodePort`,
   `database`, `preStopSleepSeconds`). The five services are deployed and configured the same way,
   so five copies of near-identical templates would only drift. Shared environment lives in
   `global.env`; a service's `env` wins. `simulator.enabled` drops the simulator, and
   `metrics.serviceMonitor.enabled` is reserved for the monitoring stack. Configuration is entirely
   environment variables, as in compose; a ConfigMap checksum on the pod template rolls the pods when
   it changes.
4. **The cluster runs the `dev` profile, with its seed data.** `global.springProfiles` defaults to
   `dev`, which loads the demo cards CARD-001..003 and the tariffs and starts the simulator's fast
   scenario, so a fresh cluster produces sessions and CDRs within a minute. The database password
   comes from the Secret `chargeflow-db` (`db.existingSecret`), which `scripts/kind-up.ps1` creates
   with the documented local-development password `chargeflow` and which Postgres reads too. Setting
   `db.existingSecret` to empty lets the chart create that Secret from `db.password`, for demos only.
   A real environment sets `global.springProfiles` to a profile without seeds and brings its own
   Secret.
5. **Hardened containers.** Every application pod runs as the image's numeric user 10001
   (`runAsNonRoot`), with `readOnlyRootFilesystem`, `allowPrivilegeEscalation: false`, all
   capabilities dropped, the `RuntimeDefault` seccomp profile and no service-account token. The JVM
   and Tomcat only need `/tmp`, which is an `emptyDir`. `enableServiceLinks: false` is required, not
   cosmetic: otherwise the `redis` Service injects `REDIS_PORT=tcp://...`, which Spring would read as
   the Redis port (and the `kafka` Service a `KAFKA_PORT` that the Kafka image turns into a broker
   property). The infra pods also run as their images' non-root users with privilege escalation off
   and capabilities dropped; only Redis also has a read-only root filesystem, since the Postgres and
   Kafka entrypoints write configuration into the image.
6. **Probes, shutdown and boot order.** Liveness uses `/actuator/health/liveness`, readiness
   `/actuator/health/readiness` extended with the service's own dependencies (`db`, `redis`) through
   `MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE`, so a pod is only ready when it can serve. A
   `startupProbe` (up to 5 min) protects slow JVM starts. Services must start in any order: session
   and billing let Flyway retry the connection (`SPRING_FLYWAY_CONNECT_RETRIES`), and the gateway's
   card seeder now retries until Redis is reachable instead of failing the startup, so all of them
   stay live but not ready and become ready on their own when the infrastructure arrives. Kafka
   consumers already wait out an outage (ADR 0008). Rolling updates use `maxUnavailable: 0`;
   `server.shutdown=graceful` with a 30 s phase timeout fits inside `terminationGracePeriodSeconds:
   45`, and the gateway sleeps 5 s in `preStop` so the endpoint removal reaches kube-proxy before
   Tomcat stops accepting WebSocket connections.

## Consequences

- Positive: `scripts/kind-up.ps1`, `kind-smoke.ps1` and `kind-down.ps1` give a reproducible cluster
  and an end-to-end check that every completed session has exactly one CDR across a rolling restart
  of the gateway and the session service.
- Positive: installing the application chart before the infrastructure works: pods sit at
  Running/not ready without restarts and recover by themselves.
- Positive: adding a service is a values entry, not a template.
- Negative: the infra chart is single-replica with no backups, TLS or authentication; it is only for
  development clusters, and Kafka's broker runs with replication factor 1.
- Negative: readiness that includes Postgres or Redis takes every replica of a service out of its
  Service during a dependency outage. For these services that is honest (they cannot serve), but it
  means a dependency blip shows as an outage of the service; consumers keep running regardless.
- Negative: a startup probe of 5 minutes also delays detection of a pod that hangs during startup.
- Neutral: Helm runs from PATH when installed and otherwise from the `alpine/helm` image on the
  `kind` docker network; the choice is made in one function of `kind-up.ps1`.

## Operational finding: Kafka consumers must not run on virtual threads under a 1-CPU limit

Symptom: after `kubectl rollout restart` with the simulator running, the new session-service pod
became Ready and within seconds stopped answering HTTP and stopped polling Kafka; liveness killed
it about 40 s after start (exit 143). It happened on 4 of 10 restarts in a measured loop.

Cause (from thread dumps of hung pods): the CPU limit of 1 makes the JVM see one processor, so the
virtual-thread scheduler has parallelism 1. With `spring.threads.virtual.enabled`, Spring Boot also
runs the three Kafka listener poll loops on virtual threads. During the rebalance that the old pod's
shutdown triggers, those threads held the carriers: one was pinned inside the consumer
coordinator's `synchronized` code, parked on the logback appender lock, and another sat in the
Kafka client's NIO `select` on its carrier. The third listener, next in line for the logback lock,
and all of Tomcat's request threads were never scheduled again, although idle carrier threads
existed (the scheduler does not run more workers than its parallelism plus compensation for some
blocking calls; a pinned park gets none). The probes timed out.
Not the database pool, memory or GC: no thread waited on Hikari, and the heap held about 50 MB of
its 480 MB maximum.

Fix: session-service and billing-service run their listener containers on platform threads
(`KafkaListenerThreads`, a `ContainerCustomizer`); Tomcat stays on virtual threads. The classic Kafka
consumer is one long-lived blocking thread per consumer, so virtual threads gave it nothing. With
the fix, 12 restarts in a row under the same load had no failed probe. Raising
`-XX:ActiveProcessorCount` or `jdk.virtualThreadScheduler.parallelism` only makes the stall less
likely (it needs as many stuck carriers as the parallelism), and on JDK 24+ (JEP 491) the
`synchronized` pinning goes away but the blocking selector remains, so neither replaces the fix. The
liveness probe is unchanged: a hang of this kind is exactly what it should catch.
