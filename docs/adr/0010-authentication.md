# ADR 0010: Authentication of HTTP endpoints

- Status: Accepted
- Date: 2026-12-01

## Context

Phases 1 and 2 ran on a developer machine, so the HTTP surfaces (the dashboard API, the session
service's endpoints) were open. Phase 3 puts ChargeFlow on Azure behind public endpoints, and the OCPI
roaming interface of a later task needs its own credential check (`Authorization: Token <base64>`).
Kubernetes probes and Prometheus scrapes must keep working without credentials. The project is a
demonstration backend: there are no end users, only operators, dashboards and roaming partners.

## Decision

1. **Static tokens, stored hashed.** Each token is configured as `{name, sha256, roles}` where `sha256`
   is the hex SHA-256 of the real token; the plain token never appears in configuration, images or
   logs. Tokens are long random strings, so a fast hash is sufficient (there is nothing to brute-force
   from a leaked hash, unlike passwords). That argument holds only for long random tokens: nothing
   rate-limits attempts, so `scripts/azure-deploy.ps1` refuses tokens under 32 characters or with fewer
   than 12 different characters, and the runbook asks for 43+ random characters from a password manager. The filter hashes the presented token and compares it with
   `MessageDigest.isEqual` against every configured hash without stopping at the first match.
2. **Two roles.** `read` allows GET/HEAD/OPTIONS; `admin` allows everything. 401 (missing, malformed
   or unknown credential, with `WWW-Authenticate: <scheme>`) and 403 (known token, insufficient role)
   are `application/problem+json` like the rest of the API.
3. **Our own servlet filter in a new `common-web` module, no Spring Security.** The need is one header
   check; Spring Security would add a filter chain, session and CSRF defaults to switch off, and a
   large attack and upgrade surface for it. `common-web` depends on spring-web/spring-boot with the
   servlet API provided, and `common` stays free of Spring. Services opt in with
   `@Import(TokenAuthConfig.class)`.
4. **Configurable per service**: `chargeflow.auth.enabled` (default `false`, so local runs and
   existing tests are unchanged), `scheme` (`Bearer`; OCPI uses `Token`), `base64` (OCPI sends the
   token base64-encoded), `open-paths` (default `/actuator/**`, so probes and metrics are open).
   Enabling authentication without any token fails startup. Swagger UI, `/v3/api-docs` and the static
   dashboard are not open paths: they sit behind the token when authentication is on. Paths with `..`,
   `;` or `%` are never treated as open.

## Consequences

- Tokens cannot be rotated or revoked without changing configuration and restarting (redeploying) the
  service; several tokens can be configured at once to roll over without downtime.
- A token identifies a client class (`name`), not a person: there is no per-user identity, audit trail
  or fine-grained authorization.
- The browser dashboard has no login flow; an operator uses it through a client that sends the header.
  Amended by [ADR 0018](0018-azure-dashboard-access.md): on Azure the four dashboard files are open paths
  and the page asks for a token (a read-only demo token exists for api-dashboard).
- Actuator endpoints beyond health are exposed unauthenticated if the service exposes them; the
  exposure list in each service's configuration stays the control for that.
- OIDC (tokens issued and verified by an identity provider, e.g. Microsoft Entra ID) is the next step
  if per-user identity or rotation becomes necessary; the filter would be replaced, not extended.

## Station authentication (OCPP security profile 1)

Charging stations are not HTTP clients with bearer tokens; the OCPP-J standard for them is HTTP Basic on
the WebSocket upgrade (security profile 1: username = station id, password = a station secret).

1. **Profile 1 only.** Profiles 2 and 3 (TLS with server and client certificates) are not implemented.
   TLS terminates at the ingress, so the Basic credentials never cross a network in clear text outside
   the cluster; inside the cluster traffic is plain, like the rest of the platform.
2. **Where the secrets live.** session-service owns the table `station_credential`
   (`station_id`, `secret_sha256`, `created_at`) and publishes the hashes to the Redis hash
   `chargeflow:station-secrets` (field = station id) on every change and at startup (an empty table
   leaves Redis untouched, as with the card set). The gateway only reads Redis.
3. **Issuing.** `PUT /admin/stations/{stationId}/credential` (role `admin`) generates 32 bytes from
   `SecureRandom`, encodes them base64url without padding, stores the SHA-256 and returns the plain
   secret once. A second call rotates: the old secret stops working immediately. The plain secret is
   never stored or logged.
4. **Unsalted SHA-256.** The secrets are 256-bit random values, not passwords chosen by people, so
   there is nothing to guess or precompute and a salt or a slow hash adds nothing; the same argument as
   for the API tokens above.
5. **Gateway check** (`chargeflow.gateway.station-auth.enabled`, default `false`). After the existing
   id (404) and subprotocol (400) checks, the handshake needs `Authorization: Basic ...` whose username
   equals the station id in the URL path and whose password hashes to the stored value (compared with
   `MessageDigest.isEqual`). Everything else, including a missing or malformed header and a station
   without a secret, is `401` with `WWW-Authenticate: Basic realm="ocpp"`; a station without a secret
   is deliberately not 404.

Consequences: there is no rotation history or per-secret expiry (one current secret per station),
a rotated secret takes effect on the next handshake while open connections stay up until they drop,
and credentials are not revocable without a rotate (rotate to lock a station out; there is no delete).
Writing the table and Redis are two steps: if Redis is down the call fails after the row was written, and
repeating it (or restarting session-service) repairs Redis.
