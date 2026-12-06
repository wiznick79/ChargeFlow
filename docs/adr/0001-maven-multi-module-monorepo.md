# ADR 0001: Maven multi-module monorepo

- Status: Accepted
- Date: 2026-11-30

## Context

ChargeFlow consists of five small Spring Boot services that exchange events defined in a shared
contract (event records and topic names). The project is built and maintained by one person and
must run locally with minimal ceremony. Build tool choices considered: Maven or Gradle; repository
layouts considered: one repository per service or a single monorepo.

## Decision

- One Git repository (monorepo) with a Maven multi-module build.
- A parent POM that inherits `spring-boot-starter-parent` (Spring Boot 4.2.x on Spring Framework 7.1, Java 21; see the update below). This gives a
  single place for dependency versions (Jackson, Kafka, Testcontainers, Awaitility, ...) and plugin
  configuration, so all modules stay on the same versions.
- A `common` module (plain library, no Spring) holds the event records, topic names and JSON
  configuration. Services depend on it; they do not depend on each other.
- Unit tests are `*Test` (Surefire); integration tests are `*IT` (Failsafe) and run in `mvn verify`.
- Only the service modules apply `spring-boot-maven-plugin`, producing layered executable jars.

## Consequences

- Positive: a change to an event schema and all its producers/consumers lands in one commit and one
  CI run; `mvn verify` validates the whole system; no artifact publishing needed to share `common`.
- Positive: Maven is the build tool the owner already uses professionally.
- Negative: services are versioned and released together. Acceptable here; independent deployability
  at runtime is preserved because services only share the event contract, not code paths or tables.
- Negative: `common` is a coupling point. It is kept deliberately thin (data records and constants)
  and events evolve additively (see the schema rules on `StationEvent`).

## Update 2026-12-06: Spring Boot 4.2

The parent moved from Spring Boot 3.5.16 (Spring Framework 6.2) to **Spring Boot 4.2.0 (Spring Framework
7.1.0)**. OSS support for Boot 3.5.x ended in 2026-06, and two spring-webmvc CVEs (CVE-2026-47884,
CVE-2026-47890) are fixed only on Framework 7. Boot 4.2.x has OSS support until 2027-12
(spring.io support table, read 2026-12-06). Other versions now come from the Boot 4.2 BOM: Jackson 3.1 (`tools.jackson`), Tomcat 11,
Kafka clients 4.4, Testcontainers 2.0, Flyway 12, Micrometer 1.18. springdoc is 3.2.x. What changed for
the modules:

- Boot 4 is split into modules, and an auto-configuration only applies when its starter is present.
  The services therefore use `spring-boot-starter-webmvc`, `spring-boot-starter-flyway` and
  `spring-boot-starter-kafka` instead of the bare `flyway-core` / `spring-kafka`, plus
  `spring-boot-micrometer-tracing-opentelemetry` for tracing. Tests use `spring-boot-starter-webmvc-test`,
  `spring-boot-starter-actuator-test` and `spring-boot-micrometer-tracing-test`, and
  `@AutoConfigureObservability` became `@AutoConfigureMetrics` plus `@AutoConfigureTracing`.
- `common` is on Jackson 3. `ChargeFlowJson` is built with `JsonMapper.builder()` and keeps two Jackson 2
  defaults on purpose: properties in declaration order (Jackson 3 sorts them alphabetically) and lenient
  null/absent primitives. Without them, the wire format would change and older events would be rejected.
  Annotations are still `com.fasterxml.jackson.annotation`.
- Testcontainers 2 renamed its artifacts to `testcontainers-*`, and `PostgreSQLContainer` moved to
  `org.testcontainers.postgresql`.
