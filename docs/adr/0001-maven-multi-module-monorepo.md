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
- A parent POM that inherits `spring-boot-starter-parent` (Spring Boot 3.5.x, Java 21). This gives a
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
