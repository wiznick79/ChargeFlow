# Azure demo dashboard: design

Date: 2026-12-02. Status: draft for approval. Builds on ADR 0010 (HTTP authentication), ADR 0015/0016
(Azure target, GitOps), `docs/azure.md` (runbook) and the first real apply recorded there.

## Intent and why

The owner wants to deploy the whole ChargeFlow stack to Azure at any time, on demand, and show it: to
themself while it runs, and to other people (for example in an interview). The first real apply proved the
pipeline works, but the dashboard cannot be opened in a browser on Azure, and a fresh deployment shows an
empty dashboard behind a certificate warning. A demo needs three things to be true on every deployment:

1. the dashboard opens in a browser, protected by a token that is safe to say aloud;
2. the browser trusts the certificate (no security warning);
3. there is something to look at: live simulated stations and sessions.

## Today (what was found)

- The ingress publishes only `/api`, `/ocpi`, `/admin`, `/ocpp`. The dashboard files (`index.html`,
  `app.js`, `style.css`) are static resources of api-dashboard at `/`, which is not routed (404).
- With auth on, every path of api-dashboard except `/actuator/**` needs `Authorization: Bearer <token>`
  (ADR 0010 point 4 says so, and its consequences say the browser dashboard has no login flow). A browser
  cannot send that header on a page load, and `app.js` calls `fetch()` without it, so even a loaded page
  would get 401s from `/api/**`.
- Smoke check 15 asserts `/actuator/health` and `/actuator/prometheus` are not reachable through the
  ingress. A `/` prefix route to api-dashboard would break it.
- Certificates: the addons root defaults to the Let's Encrypt staging issuer (browser warning); the switch to
  production is documented but was never exercised.
- The station simulator image is built into ACR, but `values-azure.yaml` has `simulator.enabled: false` and the
  gateway requires a station secret (`PUT /admin/stations/{id}/credential` returns a random secret once;
  the simulator uses one password for all its stations).
- Local runs (auth off) must keep working exactly as today.

## Goals

- G1. Open `https://<ingress host>/` in a browser: the dashboard loads, asks for a token, and then behaves as
  it does locally. No browser extension, proxy or command line.
- G2. A **read-only demo token** that can be shown on screen: valid only for api-dashboard, role `read`,
  so it cannot call `/admin` (session-service) or OCPI, and it dies with the teardown.
- G3. Trusted certificate on every demo deployment (production Let's Encrypt), with the staging issuer as
  the fallback.
- G4. Live data: a script that starts simulated stations against the deployed gateway on demand.
- G5. The dashboard on Azure is covered by the existing smoke test, extended, and documented in the runbook.

## Non-goals

- A login page, cookies, sessions, OIDC or any identity provider (ruled out: needs an IdP and a client
  registration that would have to be re-created on every deployment, against "deploy anytime").
- Per-user identity, token rotation without redeploy, or write access from the dashboard.
- A one-command deploy/destroy wrapper for the whole Azure stack: a follow-up that builds on this.
- Running the simulator inside the cluster (see Decisions, demo traffic).
- Changing the services' behaviour, the API, or the Event Hubs/Postgres/Redis setup.

## Anti-goals (a failure even if it technically works)

- Static-file routes that also expose `/actuator/**`, Swagger or any API path without a token.
- The demo token able to read `/admin/**` data or anything outside api-dashboard.
- Local development, tests or the kind cluster needing a token or behaving differently.
- A token, or a hash of one, in the repository, an image, a log or Terraform state.

## Constraints

- No Spring Security (ADR 0010): the existing `TokenAuthFilter` and its `open-paths` setting are the mechanism.
- Auth stays opt-in per service (`AUTH_ENABLED`); the dashboard keeps working with auth off.
- `textContent` only in the dashboard (no `innerHTML`), as today.
- Secrets reach pods only through Key Vault, the CSI driver and the synced Secret `chargeflow-backends`
  (the chart lists the secret names in `secrets.keyVault.objects`; a listed secret that does not exist in the
  vault leaves every pod in `ContainerCreating`).
- Azure for Students limits seen in the first apply (region policy, quota) are inputs of the demo
  config, not code.

## Approaches considered

- **A. Serve the UI from api-dashboard through the ingress, with a token form in the page.** Chosen.
  Smallest change, no new image, no new moving part. Cost: the token lives in page JavaScript, so XSS
  matters (mitigated by `textContent` and a strict CSP).
- **B. A separate nginx container for the UI.** Cleaner separation (API fully behind the token, auth config
  untouched), but a new image to build, scan, push and promote, plus a Deployment and Service, for four
  static files.
- **C. An auth proxy with a login page (for example oauth2-proxy).** The proper login flow, but needs an
  identity provider and per-deployment client registration. Rejected.

## Decisions

### D1. Routing (approach A)

The Helm ingress gets four `Exact` routes to api-dashboard: `/`, `/index.html`, `/app.js`, `/style.css`.
Never a `/` prefix route. api-dashboard's open paths become `/actuator/**` plus those four paths, set
through the same environment variables as its other settings (`values-azure.yaml`); the chart default for
other environments stays as it is. `chart` rendering and `scripts/helm-azure-check.ps1` assert the exact
route list (no `/` prefix, still no `/actuator`).

### D2. The page

- On load `app.js` calls the API; with auth off (local run) it works as today and no form is shown.
- On a 401 it shows a small in-page token form (not `window.prompt`), stores the accepted token in
  `sessionStorage` (cleared when the tab closes; never `localStorage`, never a cookie), and retries.
- Every `getJson` sends `Authorization: Bearer <token>` once a token is stored. A later 401 clears the
  token and shows the form again with a short message.
- A "Sign out" control clears the stored token.
- api-dashboard sets `Content-Security-Policy: default-src 'self'` (no inline script or style: the existing
  files must comply), `X-Content-Type-Options: nosniff` and `Referrer-Policy: no-referrer` on its static
  responses. Where this lives (filter or resource handler) is the builder's call.

### D3. Tokens

- api-dashboard accepts two tokens: `operator` (`admin,read`, the existing `api-token-sha256`, slot
  `AUTH_TOKENS_0_*`) and `demo` (`read`, new Key Vault secret `demo-token-sha256`, slot `AUTH_TOKENS_1_*`,
  which `application.yml` already binds and `values-azure.yaml` leaves unused). session-service and
  ocpi-service do not know the demo token at all, so they answer it with 401 (unknown token), not 403.
  This is deliberate: the token has no meaning outside api-dashboard.
- The dashboard stays public to anyone with the URL, with the token as the only gate (call: no ingress IP
  allowlist, because the owner shows it to other people from unknown networks).
- `demo-token-sha256` is added to `secrets.keyVault.objects` and created by the operator in runbook step 4
  exactly like the other two hashes (the token never passes through Terraform).
- The demo token is a normal long random token generated at deploy time and stored in the password
  manager; "safe to show" comes from its scope (read-only, api-dashboard only, simulated data, one
  deployment), not from being short or fixed.

### D4. Trusted certificate

The demo configuration deploys with `acme_server = "production"` from the start, so the first certificate is
trusted. If issuance fails (rate limit, challenge), the runbook's existing staging path is the fallback. The
README/runbook record the one thing not verified yet: whether `cloudapp.azure.com` hostnames hit Let's
Encrypt's per-registered-domain limits across repeated deployments (the host name changes each deploy).

### D5. Demo traffic

A script `scripts/azure-demo-traffic.ps1` run from the owner's machine:

- takes the ingress host and the operator token (SecureString or environment variable, as
  `azure-smoke.ps1` does), registers a credential for each station through `PUT /admin/stations/{id}/credential`,
  and starts one station-simulator container per station against `wss://<host>/ocpp` with that station's secret;
- runs until stopped (Ctrl+C) and removes the containers; `-Stations` defaults to 3; the sessions repeat
  continuously at the simulator's normal pace, with the same fast scenario as the local demo;
- needs the simulator to start at a station index other than 1, because the simulator numbers its stations
  from `CF-001` and uses one password for all of them: a small, backwards-compatible property
  (`chargeflow.simulator.first-station-index`, default 1, affecting the station numbering only) so that
  N containers can be `CF-001`..`CF-00N` with one secret each;
- runs the simulator with the owner's local Docker, from an image built locally from the repository
  (`docker/service.Dockerfile`, `MODULE=station-simulator`), not from ACR: ACR is destroyed with each
  deployment and pulling from it needs `az acr login`. The container reaches `wss://<host>/ocpp` over the
  internet like any station. The dashboard is GET-only (its single `fetch` has no method), so a read-only
  token is enough for everything the page does.

The simulator is deliberately not an in-cluster workload: it would need a station secret that only exists
after an `/admin` call, i.e. a bootstrap Job plus a vault write, for a feature used only while the owner is
at the keyboard.

### D6. Verification and docs

- `scripts/azure-smoke.ps1` gains checks (new exit codes appended, existing ones unchanged): `GET /` is 200
  without a token and the body contains the dashboard, `/app.js` and `/style.css` are 200, `GET /api/stations`
  is still 401 without a token, the demo token gets 200 on `/api/stations` and **401** on
  `PUT /admin/stations/CF-001/credential` (session-service does not know the demo token; this check proves
  the token cannot reach the admin surface), the operator token still works. Check 15 (actuator not reachable) must keep passing.
- Unit/integration tests: `app.js` token flow (no framework: whatever the project already uses for the
  static files, or a small DOM test), api-dashboard open-paths test (the four paths open, `/api/**` and
  `/actuator/env` behaviour unchanged), the chart/Helm check, and the simulator property.
- ADR: a new ADR (0018) records that the static dashboard files become open paths on Azure, the demo
  token, the CSP, and amends ADR 0010's "no login flow" consequence to point to it.
- `docs/azure.md`: runbook step 4 (three hashes, with the demo token), step 6-10 (production certificate,
  demo traffic, what to open), diagnostics rows, and the "Results" section updated after the next real
  deployment. `docs/architecture-map.html` gets the dashboard path if the ingress is drawn there.

## Left to the builder

File layout and names inside the modules, the CSP delivery mechanism, the exact form markup and styling
(consistent with the existing dark/light dashboard), the simulator image source in the traffic script, test
structure, and the order of the work.

## Not verified (must be recorded, not assumed)

- Let's Encrypt production issuance on `*.cloudapp.azure.com` and its rate limits across repeated deploys.
- That the browser dashboard works end to end through the real ingress (this is the point of the next real
  deployment and gets its own entry in "Results of the first real apply" style notes).
