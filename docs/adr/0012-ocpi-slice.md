# ADR 0012: OCPI 2.2.1 slice (Locations and CDRs, CPO, pull)

- Status: Accepted
- Date: 2026-12-01

## Context

Roaming partners (eMSPs) need to see where our stations are, whether they are free, and what a
session on them cost. OCPI 2.2.1 is the protocol for that. The full protocol is large: a credentials
handshake between parties, push and pull for a dozen modules, and both the CPO and the eMSP role.
ChargeFlow has stations (OCPP 1.6), live state in Redis, sessions (session-service) and priced CDRs
(billing-service); it has no tariffs per partner, no tokens from partners, and no addresses or
positions for its stations.

## Decision

1. **A new module `ocpi-service`** (port 8085, package `dev.chargeflow.ocpi`) implements the CPO
   side of OCPI 2.2.1, pull only:
   - `GET /ocpi/versions` and `GET /ocpi/2.2.1` (version details listing `cdrs` and `locations`, role
     `SENDER`);
   - Locations sender: `GET /ocpi/cpo/2.2.1/locations` and `.../locations/{location_id}`;
   - CDRs sender: `GET /ocpi/cpo/2.2.1/cdrs`.

   Every response is the OCPI envelope (`data`, `status_code`, `status_message`, `timestamp`), JSON in
   snake_case, optional fields left out when empty. `X-Request-ID` and `X-Correlation-ID` are echoed.
2. **Not implemented** (each is a separate, later piece of work):
   - the credentials module and registration handshake (`POST /credentials`, token exchange). Partner
     tokens are configured by the operator as static tokens (ADR 0010) instead, so version details
     do not list `credentials`, which a strict partner implementation will notice;
   - push (the CPO calling the eMSP's receiver interfaces on changes), so partners must poll;
   - the Sessions, Tariffs, Tokens, Commands, ChargingProfiles and HubClientInfo modules;
   - the eMSP role and any receiver interface;
   - the EVSE and connector sub-object GETs (`.../locations/{id}/{evse_uid}[/{connector_id}]`).
3. **Locations are data, not discovery.** OCPP 1.6 stations report vendor, model and connector
   states, never an address, position or time zone, and OCPI requires all three. So locations live in
   the one table this service owns, `ocpi.station_location` (Flyway `V1__locations.sql`, schema
   `ocpi`), keyed by station id, which is also the OCPI location id. A station without a row is not
   published: guessing a position would be worse than not listing it. The `dev` profile seeds
   fictional Berlin addresses for the simulator's `CF-001`..`CF-003` and the Azure smoke station `CF-004` (`db/dev/R__dev_seed_locations.sql`).
   EVSEs are derived at request time: one EVSE per connector known in the station's Redis hash
   (connector 0, the station itself, excluded), `uid = <stationId>-<connectorId>`, an eMI3 `evse_id`
   `<country>*<party>*E<station>*<connector>`, and exactly one OCPI connector (id `1`) described by
   configurable defaults (`chargeflow.ocpi.connector.*`: `IEC_62196_T2`, `SOCKET`, `AC_3_PHASE`,
   400 V, 32 A), because OCPP 1.6 does not report the hardware.
4. **EVSE status mapping** (checked against the OCPI 2.2.1 `Status` enum: AVAILABLE, BLOCKED, CHARGING,
   INOPERATIVE, OUTOFORDER, PLANNED, REMOVED, RESERVED, UNKNOWN):

   | OCPP 1.6 (`ConnectorStatus`) | OCPI 2.2.1 | Why |
   |---|---|---|
   | AVAILABLE | AVAILABLE | free |
   | PREPARING | BLOCKED | a car is plugged in but not charging yet; OCPI's "not accessible because of a physical barrier, i.e. a car" |
   | CHARGING | CHARGING | in use |
   | FINISHING | CHARGING | the session is still open and the car still connected, so the EVSE is in use |
   | UNAVAILABLE | INOPERATIVE | taken out of service, not broken |
   | FAULTED | OUTOFORDER | broken |

   The table is the brief's, unchanged; PREPARING could also be read as CHARGING ("in use") and some
   CPOs map it so, but BLOCKED tells a driver the same thing (not free) and matches the definition
   better. Added: a station whose online flag has expired, or a connector without a recognised
   status, is `UNKNOWN`, which OCPI defines as "no status information available (also used when
   offline)". `EvseStatusMapperTest` is a table test over every `ConnectorStatus` value.
5. **`last_updated`.** A Location's `last_updated` (and that of its EVSEs and connectors) is the
   row's `last_updated`; a CDR's is its `created_at` (CDRs are immutable). Times are whole seconds,
   UTC. Live status changes do **not** move `last_updated`: OCPI asks for that, but it would need the
   live state in Postgres (or a write on every StatusNotification) so that `date_from` can filter on
   it in SQL. A partner that wants current status must fetch the list without `date_from`; status
   push is the proper fix and is out of scope (2).
6. **CDR mapping.** `id` is the CDR UUID, `session_id` the session UUID; `total_energy` kWh with scale
   3; `total_time` hours with scale 4 from start to stop; `total_cost.excl_vat` the stored `amount`
   with scale 2 in the CDR's `currency` (no VAT is known, so `incl_vat` is left out), with
   `total_energy_cost`, `total_fixed_cost` (start fee) and, when there was idle time,
   `total_parking_time`/`total_parking_cost`; one charging period with `ENERGY`, `TIME` and, when
   there was idle time, `PARKING_TIME`. `cdr_token.uid` and `contract_id` are the RFID `id_tag`, type
   `RFID`, and `auth_method` is `WHITELIST` (the gateway checks the local card set; no eMSP is asked).
   The token's `country_code`/`party_id` are our own (`chargeflow.ocpi.country-code`/`party-id`), as
   are the CDR's, because cards are issued by this operator, not by a partner. `cdr_location` repeats
   the location and adds the EVSE; the connector comes from `session.charging_session.connector_id`,
   so this service reads the `session` schema as well as `billing` (both read-only, like ADR 0005).
   `tariffs` is left out (zero or more; there is no Tariffs module).
7. **CDRs of stations without a location are filtered in SQL** (controller ruling 2): the CDR query
   inner-joins `billing.charge_detail_record` with `ocpi.station_location` on `station_id`, so
   `X-Total-Count`, `offset` and `limit` count only CDRs that are returned and pages never come out
   short or inconsistent. The left-out CDRs in the requested window are counted per request in the
   same transaction; the counter `ocpi_cdr_skipped_total` grows by that number and one WARN line per
   request names the stations (at most ten). Adding the location row later publishes those CDRs
   with their original `last_updated`, so a partner that only polls with `date_from` would miss them:
   operators should create locations before stations go live.
8. **Pagination** (OCPI transport and format): `offset` (default 0) and `limit` (default 50, maximum
   100); `date_from` inclusive and `date_to` exclusive on `last_updated`; ordered by `last_updated`
   then id, so a partner can continue from its last `last_updated`; headers `X-Total-Count`,
   `X-Limit`, and `Link: <url>; rel="next"` when more objects exist, keeping the other parameters.
   Count and page are read in one read-only `REPEATABLE READ` transaction, so they agree.
   **Deviation from the brief, following the specification:** the brief asked for `limit=101` to be
   answered with status 2001. OCPI 2.2.1 says the server may return fewer objects than requested
   because it "limits the maximum number of objects to return", and that `X-Limit` reports that
   maximum; its own example caps a request for 2000 at 100 (`transport_and_format.asciidoc`,
   "Pagination Examples", branch `release-2.2.1-bugfixes` of github.com/ocpi/ocpi, checked 2026-12-01:
   `limit=2000` answered with a `Link` of `limit=100` and `X-Limit` 100). So a limit above 100 is capped
   (`X-Limit: 100`, status 1000). `limit=0`, a negative `limit` or `offset`, a non-integer, an
   unparsable date or `date_from >= date_to` remain invalid: HTTP 200 with `status_code` 2001 (OCPI:
   a request that reaches the OCPI layer gets an OCPI status, not an HTTP error). Dates without an
   offset are taken as UTC, as OCPI specifies.
9. **Errors.** Unknown location: HTTP 404 (OCPI: a GET of a resource that does not exist SHOULD be 404)
   with `status_code` 2003. Spring MVC errors keep their HTTP status with 2000; anything unexpected is
   HTTP 500 with 3000. Every body is the envelope.
10. **Authentication** uses the shared filter (ADR 0010) with `scheme: Token` and `base64: true`:
    OCPI 2.2.1 sends `Authorization: Token <base64 of the credentials token>`; the configured hash
    is the SHA-256 of the token itself. Partner tokens get role `read`. The versions endpoints need
    the token too (OCPI protects them); only `/actuator/**` is open. OCPI 2.2.1 only says a missing
    or unknown token is HTTP 401; this service also answers with the OCPI envelope (`status_code`
    2000) instead of problem+json. For that, `common-web` gained a small, backward-compatible
    extension point: an optional `TokenAuthFailureWriter` bean that the filter uses for 401 and 403
    bodies; without one (every other service) the body is problem+json as before.
11. **Data access.** The service owns schema `ocpi` (Flyway, `create-schemas: true`, JDBC URL with
    `currentSchema=ocpi`), so its DataSource is writable and does not use `readOnlyMode=always` as
    api-dashboard does. The reads of `billing` and `session` are schema-qualified `SELECT`s in
    `@Transactional(readOnly = true)` transactions, which the PostgreSQL driver turns into read-only
    transactions. `OcpiApiIT` creates those tables with the owning services' migrations, so a schema
    change that breaks the queries fails the build (as in ADR 0005).
12. **Packaging** as for the other services: compose `apps` profile, the CI image matrix, `kind-up.ps1`,
    and a `services` entry in the chart without a NodePort (a partner-facing endpoint belongs behind
    an ingress with TLS; locally `kubectl port-forward`). `kind-smoke.ps1` checks `GET /ocpi/versions`
    through a short-lived port-forward.

## Consequences

- Positive: a partner can list our locations with live EVSE status and fetch priced CDRs with
  standard OCPI tooling; the module is read-only towards the rest of the system and adds one small
  table.
- Positive: unlisted stations cannot leak CDRs, and paging stays consistent (7).
- Negative: no credentials handshake, so onboarding a partner is manual (token hash in configuration,
  partner given our versions URL out of band); no push, so status is only as fresh as the partner's
  polling, and `last_updated` does not reflect status changes (5).
- Negative: this service reads two other services' tables, widening the coupling of ADR 0005; the
  same mitigation (tests against their real migrations) applies, and an event-built read model is the
  long-term fix.
- Negative: connector hardware is one configured default for every connector; a mixed fleet needs a
  per-connector table.
