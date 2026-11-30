# ChargeFlow

An event-driven backend for an EV charging network. Simulated stations speak a subset of the public
**OCPP 1.6J** protocol; the backend turns messages into charging sessions and priced charge detail
records (CDRs), keeps live station state in Redis, and exposes a REST API and a small dashboard.

Built with Java 21, Spring Boot 3.5, Kafka (KRaft), PostgreSQL 16, Redis and Testcontainers.
Design decisions are recorded in [docs/adr](docs/adr).

> **Status:** Phase 1, milestone M2 (gateway and simulator). Stations can connect, run full charging
> sessions and have their messages published to Kafka. Session, billing and API services are still
> skeletons.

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
| `common` | Event records, topic names, JSON config, OCPP frame/payload model (library) | – |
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

2. Build and test everything (integration tests start their own containers, so Docker must be running):

   ```powershell
   mvn verify
   ```

3. Start the gateway, then the simulator (two terminals). The `dev` profile seeds the demo cards and
   makes the simulator fast, reproducible (fixed seed) and slightly unreliable (random disconnects,
   faults and duplicate messages):

   ```powershell
   mvn -pl ocpp-gateway spring-boot:run "-Dspring-boot.run.profiles=dev"
   ```

   ```powershell
   mvn -pl station-simulator spring-boot:run "-Dspring-boot.run.profiles=dev"
   ```

4. Watch the events arrive, either in Kafka UI (topic `ocpp.station-events`) or on the console:

   ```powershell
   docker exec chargeflow-kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server localhost:9092 --topic ocpp.station-events --from-beginning --property print.key=true
   ```

Gateway metrics (connected stations, messages by action and outcome, errors by code) are at
http://localhost:8080/actuator/metrics, e.g. `chargeflow.gateway.messages`.

Connection defaults match `docker-compose.yml` (Kafka `localhost:9092`, Postgres `localhost:5432`
db/user/password `chargeflow`, Redis `localhost:6379`). Everything is overridable through environment
variables (`KAFKA_BOOTSTRAP_SERVERS`, `REDIS_HOST`, `REDIS_PORT`, `GATEWAY_URL`, `SERVER_PORT`);
nothing secret is committed (the Postgres password is a local-development value).

Tear down (add `-v` to also delete the database volume):

```powershell
docker compose down
```

## Simulator configuration

Set under `chargeflow.simulator` in `station-simulator/src/main/resources/application.yml` (or as
command-line/environment overrides):

| Property | Default | Meaning |
|---|---|---|
| `stations`, `connectors-per-station` | 3, 2 | Fleet size; ids are `CF-001`, `CF-002`, ... |
| `message-interval` | 5s | Real time between MeterValues |
| `time-acceleration` | 60 | 1 real second = 60 simulated seconds of charging |
| `meter-values-per-session` | 12 | Length of a session |
| `sessions-per-station` | 0 | 0 = run forever |
| `seed` | unset | Set for a deterministic run |
| `failure.disconnect-probability` / `fault-probability` / `duplicate-probability` | 0 | Per-tick failure injection |

## Tests

- Unit tests: `*Test`, run by Surefire (frame parsing, payload validation, request handling,
  simulator scenarios and energy model).
- Integration tests: `*IT`, run by Failsafe during `mvn verify` with Testcontainers (Docker must be
  running). `OcppGatewayIT` drives the real gateway with a WebSocket client against Kafka and Redis.

## Roadmap

M1 Skeleton ✅ · M2 Gateway and simulator ✅ · M3 Session service · M4 Billing · M5 API and dashboard · M6 Polish and E2E
