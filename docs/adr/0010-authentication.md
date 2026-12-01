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
   from a leaked hash, unlike passwords). The filter hashes the presented token and compares it with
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
- Actuator endpoints beyond health are exposed unauthenticated if the service exposes them; the
  exposure list in each service's configuration stays the control for that.
- OIDC (tokens issued and verified by an identity provider, e.g. Microsoft Entra ID) is the next step
  if per-user identity or rotation becomes necessary; the filter would be replaced, not extended.
