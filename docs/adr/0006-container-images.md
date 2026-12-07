# ADR 0006: Container images

- Status: Accepted
- Date: 2026-11-30

## Context

Phase 2 runs the five services on Kubernetes, and `docker compose` should be able to run the whole
stack on a laptop. Every service is a Spring Boot executable jar with the same runtime needs (JRE 21,
one port, configuration through environment variables).

## Decision

1. **One Dockerfile for all modules**, `docker/service.Dockerfile`, parameterised with
   `--build-arg MODULE=<module>` (and `PORT` for `EXPOSE`). Five near-identical Dockerfiles would drift;
   one file is reviewed once. Images are named `chargeflow/<module>:dev`.
2. **The build happens inside Docker** (`maven:3.9-eclipse-temurin-21`, `mvn -pl <module> -am package
   -DskipTests`), so a laptop, CI and a fresh clone produce the same image without needing a local JDK
   or a prior `mvn package`. Poms are copied before sources and a BuildKit cache mount on `/root/.m2`
   keeps dependencies between builds.
3. **Layered extraction.** The jar is unpacked with `java -Djarmode=tools -jar app.jar extract --layers`
   (Spring Boot 3.3+, still the mode in Boot 4.2; the old `layertools` mode is gone). The layers (`dependencies`,
   `spring-boot-loader`, `snapshot-dependencies`, `application`) are copied from least to most frequently
   changing, so a code change rebuilds and pushes only the small application layer. The extracted
   `app.jar` is a thin launcher whose manifest points at `lib/`.
4. **Runtime image `eclipse-temurin:21-jre-alpine`, non-root.** A JRE only (no compiler or Maven), user
   `chargeflow` with fixed uid/gid 10001 so Kubernetes can assert `runAsNonRoot`/`runAsUser`. The JVM
   starts with `-XX:MaxRAMPercentage=75` so heap follows the container memory limit.
5. **No `HEALTHCHECK` in the image.** Kubernetes owns probes (`/actuator/health/liveness` and
   `/readiness`); a second mechanism in the image would be ignored there and confusing in compose.
6. **Compose profile `apps`** builds and runs the five services next to the infrastructure
   (`docker compose --profile apps up -d --build`), pointing them at `kafka:19092`, `postgres` and
   `redis`. The default `docker compose up -d` is unchanged, so the Maven/IDE workflow still works.
   `scripts/image-smoke.ps1` builds one image and checks its liveness probe.

## Consequences

- Positive: one reproducible build path for laptop, CI and cluster; small runtime images; fast
  incremental rebuilds thanks to layers and the Maven cache.
- Negative: a cold build (empty cache) is slower than packaging locally and copying a jar, because it
  downloads dependencies and compiles inside the container. Cache mounts mitigate this after the first
  build; the cache is per Docker host, not shared between CI runners unless one is configured.
- Negative: the Dockerfile lists every module's `pom.xml`, so adding a module means touching it.
- Negative: Alpine uses musl; if a native-library dependency ever needs glibc, switch the run stage to
  the Debian-based JRE image.
- Since 2026-12-06 the jars are Spring Boot 4.2.0 / Spring Framework 7.1.0 on Tomcat 11 (ADR 0001 update).
  The Boot 4.2 BOM ships fixed Jackson, Netty, Tomcat and PostgreSQL driver versions, so the root `pom.xml`
  overrides only lz4-java and snappy-java (kafka-clients 4.4 still pulls older ones). `.trivyignore` no
  longer needs the two spring-webmvc 6.2 entries.
- The dev password in compose is the same local-development value as in `application-dev.yml`; real
  environments inject it through the environment (Phase 2 Kubernetes tasks).
