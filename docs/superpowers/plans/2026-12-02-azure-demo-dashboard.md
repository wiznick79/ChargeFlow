# Azure Demo Dashboard Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make the dashboard usable in a browser on the Azure deployment (token form, read-only demo token), with a trusted certificate and on-demand simulated traffic, so the whole stack can be deployed and shown at any time.

**Architecture:** api-dashboard serves its own static files; the Helm ingress gets four `Exact` routes to them and api-dashboard opens exactly those paths in its token filter. The page asks for a bearer token and keeps it in `sessionStorage`. A second, `read`-only token (`demo`) is accepted by api-dashboard only. A laptop script starts simulator containers against the deployed gateway.

**Tech Stack:** Java 21 / Spring Boot 3.5 (api-dashboard, station-simulator), plain JS/HTML, Helm, PowerShell 7.4 (`scripts/*.ps1`), Terraform (docs only), Maven (`mvn`, no wrapper).

**Spec:** `docs/superpowers/specs/2026-12-02-azure-demo-dashboard-design.md` (approved). The spec wins over this plan on any conflict.

## Global Constraints

- No Spring Security (ADR 0010): use `TokenAuthFilter` and `chargeflow.auth.open-paths` (comma-separated Ant patterns, default `/actuator/**`).
- Auth stays opt-in per service (`AUTH_ENABLED`); with auth off (local runs, tests, kind) the dashboard works exactly as today and shows no token form.
- Dashboard JS renders with `textContent` only (never `innerHTML`); no inline `<script>`, no inline `<style>`, no `style=` attributes (the CSP is `default-src 'self'`).
- Token storage: `sessionStorage` only (never `localStorage`, never a cookie).
- Ingress routes for the UI are `pathType: Exact`: `/`, `/index.html`, `/app.js`, `/style.css`. Never a `/` Prefix route; `/actuator/*` stays unreachable through the ingress (smoke check 15).
- The demo token: role `read`, api-dashboard only (slot `AUTH_TOKENS_1_*`, Key Vault secret `demo-token-sha256`). session-service and ocpi-service never get it (they answer it with 401).
- No token, no hash and no station secret in the repository, an image, a log or Terraform state. Scripts take secrets as `SecureString` or environment variables, as `scripts/azure-smoke.ps1` does.
- Existing smoke exit codes (10 to 17) do not change; new codes are appended (18, 19).
- PowerShell scripts: `#Requires -Version 7.4`, `Set-StrictMode -Version Latest`, a `-SelfTest` switch for pure helpers, a `-DryRun` switch that runs nothing, in the style of `scripts/azure-smoke.ps1`.
- Commit messages end with `Co-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>`.

## Review Focus

Failure modes the spec implies that no single task's happy path covers (each gets a test in the owning task):

1. A path-traversal or look-alike request must not become an open path: `/app.js/..;/admin`, `/index.html%2e%2e`, `/app.jsx`, `/style.css.map` stay 401 (Task 2).
2. `/api/**` and `/actuator/env` behave exactly as before with the new open paths configured (Task 2).
3. With auth **off**, `GET /` returns the page and the page never shows the form; with auth **on** and no token, the first API 401 shows the form (Task 3).
4. A wrong or expired token typed into the form must show an error and keep the form; it must not loop-refresh (Task 3).
5. The chart must fail loudly, not hang pods, when the demo secret is listed but the operator forgot to create it: this is the documented `ContainerCreating` symptom, so the runbook step and its diagnostics row must name `demo-token-sha256` (Task 7).
6. The traffic script must remove its containers on Ctrl+C and on any error, and never leave a station secret in a file or on a command line (Task 6).

---

### Task 1: Simulator `first-station-index`

**Files:**
- Modify: `station-simulator/src/main/java/dev/chargeflow/simulator/SimulatorProperties.java`
- Modify: `station-simulator/src/main/java/dev/chargeflow/simulator/SimulatorRunner.java:41-46`
- Test: `station-simulator/src/test/java/dev/chargeflow/simulator/SimulatorPropertiesTest.java` (new)
- Modify: `README.md` simulator property table (near line 612)

**Interfaces:**
- Produces: record component `@DefaultValue("1") int firstStationIndex`, appended as the LAST component (after `stationPassword`; existing components are not reordered); `List<String> stationIds()` returning `stationId(firstStationIndex + k)` for `k` in `0..stations-1`; constructor validation `firstStationIndex >= 1`.

- [ ] **Step 1: Write the failing test** `SimulatorPropertiesTest`:
  - `stationIdsDefaultToOneBased`: `stations=3`, default index, ids are `CF-001, CF-002, CF-003`.
  - `firstStationIndexOffsetsTheNumbering`: `stations=2`, `firstStationIndex=5`, ids are `CF-005, CF-006`.
  - `firstStationIndexMustBePositive`: `firstStationIndex=0` throws `IllegalArgumentException` (message contains `firstStationIndex`).
  Build the record with the all-args constructor using the defaults visible in the record (`idTags` list, `new Failure(0,0,0)`).
- [ ] **Step 2:** Run `mvn -pl station-simulator -am test -Dtest=SimulatorPropertiesTest -Dsurefire.failIfNoSpecifiedTests=false`. Expected: FAIL (compile error: no `firstStationIndex`).
- [ ] **Step 3:** Add the component and `stationIds()`; extend the compact constructor's validation. In `SimulatorRunner.start()` iterate `for (int k = 0; k < props.stations(); k++)` with `number = props.firstStationIndex() + k`, id `props.stationId(number)`, seed `baseSeed + number`, and pass `k` (zero-based, selects the card) as `stationIndex`. Update any other `new SimulatorProperties(...)` call sites in tests to the new arity.
- [ ] **Step 4:** Run `mvn -pl station-simulator -am test`. Expected: all pass (existing `SimulatedStationTest`, `OcppClientAuthTest`, `StationSimulatorApplicationTest` unchanged in behaviour).
- [ ] **Step 5:** Add the `first-station-index` row to the README simulator table (default 1; first station number; with `stations` it gives `CF-<n>`..).
- [ ] **Step 6: Commit** `feat(simulator): first-station-index so several simulators can use distinct station ids`.

---

### Task 2: api-dashboard open paths and security headers

**Files:**
- Modify: `api-dashboard/src/main/resources/application.yml` (the `chargeflow.auth` block, add `open-paths: ${AUTH_OPEN_PATHS:/actuator/**}`)
- Create: `api-dashboard/src/main/java/dev/chargeflow/api/config/StaticSecurityHeadersFilter.java`
- Modify: `api-dashboard/src/main/java/dev/chargeflow/api/config/ApiConfig.java` (register the filter bean)
- Test: `api-dashboard/src/test/java/dev/chargeflow/api/ApiAuthIT.java` (add cases), `api-dashboard/src/test/java/dev/chargeflow/api/config/StaticSecurityHeadersFilterTest.java` (new, plain unit test)

**Interfaces:**
- Produces: env/property `AUTH_OPEN_PATHS` (comma-separated Ant patterns, default `/actuator/**`); `StaticSecurityHeadersFilter extends OncePerRequestFilter` that, for requests whose path is exactly `/`, `/index.html`, `/app.js` or `/style.css`, sets `Content-Security-Policy: default-src 'self'`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, and touches no other path.

- [ ] **Step 1: Write failing tests.**
  - `ApiAuthIT` gets a second nested configuration or a new class `ApiAuthOpenStaticIT` (same containers and properties as `ApiAuthIT`, plus `chargeflow.auth.open-paths=/actuator/**,/,/index.html,/app.js,/style.css`): `GET /`, `/index.html`, `/app.js`, `/style.css` → 200 without a token; `GET /api/stations` and `/api/stats/summary` → 401; `GET /actuator/env` behaves as before (not 200 unless it already was; assert equal to the status in the plain `ApiAuthIT` run); look-alikes `/app.jsx`, `/style.css.map`, `/index.html/x`, `/app.js/..;/api/stations`, `/%2e%2e/api/stations` → 401 or 404, never 200 with API data.
  - `StaticSecurityHeadersFilterTest` (MockHttpServletRequest/Response): the three headers present for each of the four paths; absent for `/api/stations`, `/actuator/health`, `/swagger-ui.html`.
- [ ] **Step 2:** `mvn -pl api-dashboard -am test -Dtest=StaticSecurityHeadersFilterTest -Dsurefire.failIfNoSpecifiedTests=false` → FAIL (class missing). The IT needs Docker (Testcontainers).
- [ ] **Step 3:** Implement the filter (exact path match on `request.getRequestURI()`), register it in `ApiConfig`, add the `open-paths` line to `application.yml` (the `TokenAuthProperties` binding already splits commas; do not change `common-web`).
- [ ] **Step 4:** `mvn -pl api-dashboard -am verify` → all pass, including the existing `ApiAuthIT` (default open paths unchanged).
- [ ] **Step 5: Commit** `feat(api-dashboard): configurable open paths and CSP headers for the static dashboard files`.

---

### Task 3: The page: token form

**Files:**
- Modify: `api-dashboard/src/main/resources/static/index.html` (a hidden `<section id="token-gate">` with a password-type input `#token-input`, a submit button, a `#token-error` message element, and a "Sign out" button `#sign-out`)
- Modify: `api-dashboard/src/main/resources/static/app.js`
- Modify: `api-dashboard/src/main/resources/static/style.css` (form styling in the existing light/dark scheme)
- Test: `api-dashboard/src/test/java/dev/chargeflow/api/StaticAssetsTest.java` (new, no Spring context: reads the classpath resources)

**Interfaces:**
- Consumes: Task 2's open paths (so the page loads) and the existing `getJson(path)` in `app.js:8`.
- Produces in `app.js`: `const TOKEN_KEY = "chargeflow.token"` (a `sessionStorage` key), `function authHeaders()` (returns `{Authorization: "Bearer <token>"}` when a token is stored), `getJson` sending those headers, `showTokenGate(message)` / `hideTokenGate()`, `signOut()`.

- [ ] **Step 1: Write the failing test** `StaticAssetsTest`: `index.html` has no inline `<script>` body, no `<style>` element, no `style=` attribute and no `on*=` handler attributes (CSP compliance); contains elements with ids `token-gate`, `token-input`, `token-error`, `sign-out`; `app.js` contains no `innerHTML`, no `localStorage`, no `document.cookie`, and does contain `sessionStorage`.
- [ ] **Step 2:** Run `mvn -pl api-dashboard test -Dtest=StaticAssetsTest` → FAIL (ids missing).
- [ ] **Step 3: Implement behaviour** (all of it in `app.js`; no framework):
  - `getJson` adds `authHeaders()`. On HTTP 401: remove any stored token, call `showTokenGate("Enter a token to continue")` if none was stored, or `showTokenGate("That token was not accepted")` if one had been sent; then throw so the polling loop skips this round. On other errors keep today's behaviour.
  - The form submit handler stores the typed value, clears the input, hides the gate, and triggers an immediate refresh; an empty value is rejected without a request.
  - While the gate is visible the polling loop must not hammer the API (skip the refresh); polling resumes after a successful submit.
  - `#sign-out` clears the key and shows the gate; it is visible only while a token is stored.
  - With auth off (no 401 ever) nothing changes: the gate stays hidden and "Sign out" stays hidden.
  - The "API docs" nav link (`swagger-ui.html`) is hidden once a token has been stored (on Azure Swagger is behind the token and not routed).
- [ ] **Step 4:** `mvn -pl api-dashboard test -Dtest=StaticAssetsTest` → PASS; then `mvn -pl api-dashboard -am verify` → PASS.
- [ ] **Step 5: Browser verification (manual, record the result in the commit message).** Start the local stack with api-dashboard auth ON: run the demo as usual (`scripts/demo.ps1`), stop api-dashboard, start it with `AUTH_ENABLED=true AUTH_TOKENS_0_NAME=t AUTH_TOKENS_0_ROLES=read AUTH_TOKENS_0_SHA256=<sha256 hex of a test token> AUTH_OPEN_PATHS=/actuator/**,/,/index.html,/app.js,/style.css` (from a `mvn -pl api-dashboard spring-boot:run "-Dspring-boot.run.profiles=dev"` shell, same ports). In the browser pane open `http://localhost:8084/`: the form appears; a wrong token shows "not accepted" and keeps the form; the right token fills the tables; reloading in the same tab stays signed in; "Sign out" returns to the form; a fresh tab asks again. Also verify with auth OFF that no form ever appears. Check the console is clean and the response headers of `/` carry the CSP.
- [ ] **Step 6: Commit** `feat(api-dashboard): token form for the dashboard when authentication is on`.

---

### Task 4: Helm chart: routes, demo token wiring, chart check

**Files:**
- Modify: `deploy/helm/chargeflow/templates/ingress.yaml` (routes list, header comment)
- Modify: `deploy/helm/chargeflow/values.yaml` (`secrets.keyVault.objects`: add `demo-token-sha256`)
- Modify: `deploy/helm/chargeflow/values-azure.yaml` (anchor `demoToken`, api-dashboard `env` and `secretEnv`, header comment listing the six secret keys)
- Modify: `scripts/helm-azure-check.ps1` (expected routes, the catch-all rule, demo-token wiring assertions)

**Interfaces:**
- Produces: ingress paths `/ Exact`, `/index.html Exact`, `/app.js Exact`, `/style.css Exact` to `api-dashboard:8084` on the `chargeflow` Ingress (the one carrying the cert-manager annotation); api-dashboard env `AUTH_OPEN_PATHS: "/actuator/**,/,/index.html,/app.js,/style.css"`, `AUTH_TOKENS_1_NAME: demo`, `AUTH_TOKENS_1_ROLES: read`, and secret env `AUTH_TOKENS_1_SHA256` from Secret key `demo-token-sha256` of `chargeflow-backends`.

- [ ] **Step 1: Write the failing assertions** in `scripts/helm-azure-check.ps1` (it renders the chart and asserts; add before changing the chart):
  - `$expectedRoutes` gains the four `Exact` lines; the catch-all check changes from `'^/(actuator|$| )'` to reject any route that starts with `/actuator`, and any `/ Prefix` route (the `/ Exact` route is allowed and required).
  - api-dashboard Deployment: env `AUTH_TOKENS_1_ROLES=read`, `AUTH_TOKENS_1_NAME=demo`, a secretKeyRef `AUTH_TOKENS_1_SHA256` → `demo-token-sha256`, and `AUTH_OPEN_PATHS` containing exactly the five patterns.
  - session-service, ocpi-service and every other Deployment: no env referencing `demo-token-sha256`.
  - the SecretProviderClass `objects` list includes `demo-token-sha256`.
- [ ] **Step 2:** `pwsh scripts/helm-azure-check.ps1` → FAIL on the new assertions (run it before editing the chart; it needs `helm`).
- [ ] **Step 3:** Edit the three chart files. The route list uses the existing `$routes` tuples (path, pathType, service); update the header comment of `ingress.yaml` (it currently says "no catch-all /": say exactly which four `Exact` paths are served and why `/` is Exact only).
- [ ] **Step 4:** `pwsh scripts/helm-azure-check.ps1` → PASS. Also run `helm lint deploy/helm/chargeflow` and the kind-values render the script already covers (no Ingress, no SecretProviderClass with default values).
- [ ] **Step 5: Commit** `feat(helm): serve the dashboard through the ingress and add the read-only demo token for api-dashboard`.

---

### Task 5: Smoke test: UI and demo-token checks

**Files:**
- Modify: `scripts/azure-smoke.ps1` (new `$ExitCodes` entries `Dashboard = 18`, `DemoToken = 19`; new optional parameter `-DemoToken` SecureString, environment fallback `CHARGEFLOW_DEMO_TOKEN`; new checks; self-test cases; header documentation)

**Interfaces:**
- Consumes: existing helpers `Invoke-SmokeRequest`, `Add-Result`, `Register-Failure`, `Get-BearerAuthorization`, `Resolve-Secret`, `$urls` map.
- Produces: check 18 (always): `GET /` is 200 without a token and its body contains `<title>ChargeFlow</title>`; `/app.js` and `/style.css` are 200; `/index.html` is 200. Check 19 (only when a demo token is supplied; otherwise one `SKIP` line, not a failure): `GET /api/stations` with the demo token is 200; `PUT /admin/stations/CF-001/credential` with the demo token is 401. Check 15 and 16 unchanged.

- [ ] **Step 1: Write failing self-test cases** inside `Invoke-SelfTest`: exit codes remain distinct including 18 and 19; a pure helper `Test-DashboardBody([string] $Body)` returns true for a body containing the title and false otherwise; `$urls` contains `root`, `appJs`, `styleCss`, `adminCredential` built by `New-HttpsUrl`.
- [ ] **Step 2:** `pwsh scripts/azure-smoke.ps1 -SelfTest` → FAIL (helper missing).
- [ ] **Step 3:** Implement helper, URLs, parameter, the two check blocks (use `Add-Result 18 ...` / `Add-Result 19 ...` and `Register-Failure $ExitCodes.Dashboard` / `.DemoToken`), and mention both codes and `-DemoToken` in the comment-based help and the `-DryRun` output (secrets masked as today).
- [ ] **Step 4:** `pwsh scripts/azure-smoke.ps1 -SelfTest` → PASS; `pwsh scripts/azure-smoke.ps1 -Host x.example.com -StationId CF-001 -DryRun` lists the new checks.
- [ ] **Step 5: Commit** `feat(smoke): check the dashboard files and the read-only demo token`.

---

### Task 6: Demo traffic script

**Files:**
- Create: `scripts/azure-demo-traffic.ps1`
- Modify: `README.md` (one short pointer under the Azure section)

**Interfaces:**
- Consumes: Task 1 (`chargeflow.simulator.first-station-index`, env `CHARGEFLOW_SIMULATOR_FIRSTSTATIONINDEX`), `PUT https://<host>/admin/stations/CF-00N/credential` (admin token; returns `{ "secret": ... }` once), the simulator properties `gateway-url`, `stations`, `station-password`, `seed` unset.
- Produces: `scripts/azure-demo-traffic.ps1 -Host <name> [-Stations 3] [-OperatorToken <SecureString>] [-SkipCertificateCheck] [-Stop] [-DryRun] [-SelfTest]`; operator token fallback environment variable `CHARGEFLOW_API_TOKEN`; containers named `chargeflow-demo-CF-00N`, all labelled `chargeflow.demo=traffic`; image tag `chargeflow/station-simulator:azure-demo`.

- [ ] **Step 1: Write the failing self-test** (pure helpers): `Get-DemoStationIds 3` → `CF-001,CF-002,CF-003`; `Test-HostName` accepts `chargeflow-abc123.polandcentral.cloudapp.azure.com` and rejects `a/b` and a URL; `New-SimulatorDockerArgs -Host h -Index 2` returns an argument array that contains `-e CHARGEFLOW_SIMULATOR_STATIONPASSWORD` as a bare variable name (no value) and contains no secret; `-Stations 0` and `-Stations 11` are rejected (cap 10).
- [ ] **Step 2:** `pwsh scripts/azure-demo-traffic.ps1 -SelfTest` → FAIL (script missing).
- [ ] **Step 3: Implement** in the style of `azure-smoke.ps1` (same parameter handling, `-DryRun` prints every docker/HTTP step with secrets masked and runs nothing):
  1. require Docker (`docker version` succeeds) unless `-DryRun`/`-SelfTest`;
  2. build once: `docker build -f docker/service.Dockerfile --build-arg MODULE=station-simulator --build-arg PORT=8081 -t chargeflow/station-simulator:azure-demo .` from the repository root;
  3. for each station id: `PUT /admin/stations/<id>/credential` with `Authorization: Bearer <operator token>` (`-SkipCertificateCheck` honoured), read `secret` into a variable (never printed, never written to a file);
  4. start one container per station with `docker run -d --rm --label chargeflow.demo=traffic --name chargeflow-demo-<id>`, passing the secret via the process environment and `-e CHARGEFLOW_SIMULATOR_STATIONPASSWORD` (name only), plus `-e CHARGEFLOW_SIMULATOR_GATEWAYURL=wss://<host>/ocpp -e CHARGEFLOW_SIMULATOR_STATIONS=1 -e CHARGEFLOW_SIMULATOR_FIRSTSTATIONINDEX=<n> -e SPRING_PROFILES_ACTIVE=dev`; with `wss://` and the staging certificate the container needs the Java trust issue handled: document that `-SkipCertificateCheck` only affects the PUT and that simulated stations need the trusted (production) certificate (the script prints that warning when the host certificate is not trusted, checked with one TLS handshake);
  5. print the dashboard URL and "press Ctrl+C to stop"; loop until interrupted; in a `finally` block remove all containers carrying the label; `-Stop` removes them without starting anything.
- [ ] **Step 4:** `pwsh scripts/azure-demo-traffic.ps1 -SelfTest` → PASS; `pwsh scripts/azure-demo-traffic.ps1 -Host demo.example.com -Stations 2 -DryRun` prints the steps and runs no docker or HTTP command.
- [ ] **Step 5: Commit** `feat(scripts): azure-demo-traffic starts simulated stations against a deployed gateway`.

---

### Task 7: ADR, runbook, demo config

**Files:**
- Create: `docs/adr/0018-azure-dashboard-access.md`
- Modify: `docs/adr/0010-*.md` (the consequence "The browser dashboard has no login flow..." gets one line pointing to ADR 0018)
- Modify: `docs/azure.md` (step 4: three hashes including `demo-token-sha256`; step 6/9: production certificate as the demo default with the staging fallback; new step "Show it": open the URL, enter the demo token, run `azure-demo-traffic.ps1`; step 10: `-DemoToken`; Diagnostics rows; remove the "Not verified" statement only after a real deployment, until then add one line saying the browser path is untested on Azure)
- Create: `deploy/terraform/demo.tfvars.example` (location `polandcentral`, `node_vm_size = "Standard_B2s_v2"`, the `github_oidc_subject` placeholder, comment on Azure for Students limits) and `deploy/terraform/addons/demo.tfvars.example` (`acme_server = "production"`)
- Modify: `deploy/terraform/README.md` (mention the two demo examples)
- Modify: `docs/architecture-map.html` only if it draws the ingress paths (add the four static routes); otherwise leave it

**Interfaces:** documentation only; ADR 0018 states: the four UI paths are open, their route type, the demo token and its scope, the `sessionStorage` choice, the CSP, the alternatives rejected (separate UI container, auth proxy) and the consequence that the token sits in page JavaScript.

- [ ] **Step 1:** Write ADR 0018 (Context, Decision numbered like ADR 0010, Consequences) and the ADR 0010 pointer.
- [ ] **Step 2:** Edit `docs/azure.md`: the step 4 code block creates `demo-token-sha256` the same way as the other two (hidden prompt, hash with the portable `Get-Sha256Hex`), the "five names" check becomes "six names", and the Diagnostics `ContainerCreating` row names `demo-token-sha256`. Add the `-DemoToken` smoke usage and the traffic-script usage.
- [ ] **Step 3:** Create the two `.example` files; they contain no secrets.
- [ ] **Step 4:** Run `pwsh scripts/terraform-policy-check.ps1` (prints PASS) and `terraform fmt -check -recursive deploy/terraform` (no output); search the docs for the stale phrases "five names" and "no login flow" and fix leftovers.
- [ ] **Step 5: Commit** `docs: ADR 0018 (Azure dashboard access), runbook updates and demo config examples`.

---

### Final verification (not a task: run before finishing the branch)

- [ ] `mvn verify` passes for the whole repository (needs Docker).
- [ ] `pwsh scripts/helm-azure-check.ps1`, `pwsh scripts/azure-smoke.ps1 -SelfTest`, `pwsh scripts/azure-demo-traffic.ps1 -SelfTest`, `pwsh scripts/terraform-policy-check.ps1` all pass.
- [ ] The browser flow of Task 3 Step 5 was observed and its outcome recorded.
- [ ] Not verifiable without a deployment (say so in the final report, do not claim it): the real ingress serving the page, production Let's Encrypt issuance, the traffic script against the real gateway, smoke checks 18 and 19 on Azure. These are exercised, and recorded in `docs/azure.md`, at the next real deployment.
