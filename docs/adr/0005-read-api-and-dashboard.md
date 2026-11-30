# ADR 0005: Read-only API over the other services' data

- Status: Accepted
- Date: 2026-11-30

## Context

The REST API and dashboard need live station state (Redis), sessions (owned by session-service) and
CDRs (owned by billing-service). The rule so far is that each service owns its tables and nobody
reads another service's tables.

## Decision

1. **api-dashboard is a read-only query service and reads the `session` and `billing` schemas
   directly.** This is a deliberate, documented exception to table ownership. The alternative
   (the API consuming `session.completed` / `billing.cdr-created` and maintaining its own copy) is the
   cleaner long-term design, but for Phase 1 it would duplicate every table, add another set of
   consumers to keep idempotent, and show nothing a portfolio reader cannot already see in the
   other services. The API owns no tables and has no migrations.
2. **Writes are impossible, not just unintended.** The JDBC URL sets `readOnlyMode=always` and the pool is
   read-only, so PostgreSQL rejects any write on these connections. A test asserts this.
3. **The schema is a contract, and it is tested.** `ApiIT` creates the tables by running the
   session-service and billing-service Flyway migrations from their source directories, then runs the
   API's queries against them. A migration that breaks the API fails the build.
4. **Live state comes from Redis, session data from Postgres.** `GET /api/stations` reads the
   station set and hashes (including the TTL-based online flag); the running sessions in station details
   come from the database because it is the source of truth (Redis only holds the latest session id).
5. **Queries.** Filters are appended only when given and always bound as parameters (never string
   concatenation of user values). Time ranges are `from` inclusive, `to` exclusive. Sessions are
   filtered by start time, CDRs by the time the session ended, both newest first. Pagination is
   `page` (0-based) and `size` (1-100, default 20) with `totalItems` and `totalPages`; offset paging
   is fine at this scale (keyset paging would be the next step for very large tables). Indexes for
   these queries live in the owning services' migrations (`idx_charging_session_*`, `idx_cdr_stopped`).
6. **Errors are RFC 9457 problem documents** (`application/problem+json`): 400 for bad paging,
   ranges or dates; 404 for an unknown station.
7. **Revenue is reported per currency.** Amounts in different currencies are never summed.
8. **OpenAPI** comes from springdoc (`/v3/api-docs`, UI at `/swagger-ui.html`); it is the one library
   added to the stack, as named in the project plan.
9. **The dashboard is static HTML, CSS and plain JavaScript** (no framework, no build step, no
   external requests). It polls the API every 3 seconds and builds the page with `textContent`, so API
   data can never inject markup.

## Consequences

- Positive: a small service, quick to read, with real integration tests; the dashboard works with
  `docker compose up` and a few `mvn` commands.
- Negative: the API is coupled to two other services' table layouts (mitigated by test 3). Moving to
  an event-built read model, or at least a dedicated read-only database role with `SELECT` on those
  two schemas only, is the right hardening step before multi-team or production use.
- Negative: no authentication or authorization yet (a Phase 1 non-goal); the API must not be
  exposed publicly as it is.
- Negative: summary statistics scan the tables; fine for a demo dataset, they would need
  pre-aggregation at scale.
