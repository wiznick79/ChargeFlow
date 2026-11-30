# ChargeFlow

An event-driven backend for an EV charging network. Simulated stations speak a subset of the public
**OCPP 1.6J** protocol; the backend turns messages into charging sessions and priced charge detail
records (CDRs), keeps live station state in Redis, and exposes a REST API and a small dashboard.

Built with Java 21, Spring Boot 3.5, Kafka (KRaft), PostgreSQL 16, Redis and Testcontainers.
See [PROJECT_BRIEF.md](PROJECT_BRIEF.md) for scope and [docs/adr](docs/adr) for design decisions.

> **Status:** Phase 1, milestone M1 (skeleton). Services start and expose health endpoints but have
> no business logic yet.

```
station-simulator --OCPP 1.6J/WebSocket--> ocpp-gateway --Kafka--> session-service --Kafka--> billing-service
                                                                       |   \                       |
                                                                   Postgres Redis              Postgres
                                                                         \    |                 /
                                                                          api-dashboard (REST + UI)
```

## Modules

| Module | Role | Default port |
|---|---|---|
| `common` | Event records, topic names, JSON config (library) | – |
| `station-simulator` | Fake OCPP stations | 8081 |
| `ocpp-gateway` | WebSocket server, publishes to Kafka | 8080 |
| `session-service` | Builds sessions, Postgres + Redis | 8082 |
| `billing-service` | Prices sessions into CDRs | 8083 |
| `api-dashboard` | REST API + dashboard | 8084 |

Java package root is `dev.chargeflow.<module>` using the short module name (`simulator`, `gateway`,
`session`, `billing`, `api`, `common`).

## Prerequisites

- JDK 21
- Maven 3.9+
- Docker with Compose v2 (Docker Desktop on Windows/macOS)

## Quick start

1. Start the infrastructure (Kafka in KRaft mode, Postgres, Redis, and a one-shot job that creates the topics):

   ```powershell
   docker compose up -d
   ```

   Optional Kafka UI at http://localhost:8090:

   ```powershell
   docker compose --profile ui up -d
   ```

2. Build and test everything:

   ```powershell
   mvn verify
   ```

3. Run a service (example: the gateway), then check its health:

   ```powershell
   mvn -pl ocpp-gateway spring-boot:run
   curl http://localhost:8080/actuator/health
   ```

Connection defaults match `docker-compose.yml` (Kafka `localhost:9092`, Postgres `localhost:5432`
db/user/password `chargeflow`, Redis `localhost:6379`). Everything is overridable through environment
variables; nothing secret is committed (the Postgres password is a local-development value).

Tear down (add `-v` to also delete the database volume):

```powershell
docker compose down
```

## Tests

- Unit tests: `*Test`, run by Surefire.
- Integration tests: `*IT`, run by Failsafe during `mvn verify` (Testcontainers; Docker must be running).

## Roadmap

M1 Skeleton ✅ · M2 Gateway and simulator · M3 Session service · M4 Billing · M5 API and dashboard · M6 Polish and E2E
