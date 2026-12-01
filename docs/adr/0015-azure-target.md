# ADR 0015: Azure target (managed backends, ingress, Key Vault secret sync)

- Status: Accepted
- Date: 2026-12-01

## Context

Phase 3 puts ChargeFlow on Azure (plan decisions 1-6 and 13). The application chart
(`deploy/helm/chargeflow`, ADR 0009) was written for kind, where `chargeflow-infra` runs Kafka, Postgres
and Redis as StatefulSets, the services are reached through NodePorts and the database password comes
from a Secret that `scripts/kind-up.ps1` creates. On Azure the same chart has to talk to managed
services over TLS with credentials nobody types into git, and expose exactly the public endpoints and
nothing else. This ADR covers the chart side (Task 7); Terraform (Tasks 8-9) creates the resources and
ArgoCD (Task 10, ADR 0016) deploys the chart.

## Decision

### Services and why

| Need | Azure service | Why |
|---|---|---|
| Kubernetes | AKS, free control-plane tier | The chart already targets Kubernetes; nothing to rewrite. |
| PostgreSQL 16 | Azure Database for PostgreSQL Flexible Server, private access in the VNet | Same engine and version as kind; Flyway and the schemas per service stay as they are. |
| Redis | Azure Managed Redis (TLS, port 10000, access key) | See "Redis" below. |
| Kafka | Event Hubs Standard, Kafka endpoint | No broker to operate; the services keep the Kafka client. See the risk below. |
| Secrets | Key Vault + AKS Secrets Store CSI add-on + workload identity | No secret in git, values files or Terraform outputs (decision 4). |
| Ingress, TLS | AKS web application routing (managed NGINX, class `webapprouting.kubernetes.azure.com`) + cert-manager, Let's Encrypt HTTP-01 | No domain purchase: the Azure-provided `<label>.<region>.cloudapp.azure.com` name. |
| Images | ACR | The cluster pulls with its kubelet identity; CI pushes through GitHub OIDC (Task 10). |

### Chart changes

All new values are off by default, and the default render is byte-identical to the previous chart
(checked with a `diff` of `helm template` before and after, with and without the observability flags).

- `values-azure.yaml` layers the Azure configuration on `values.yaml`: no infra chart, no NodePorts,
  `simulator.enabled: false`, `global.springProfiles: dev` (decision 13: the demo keeps the seed cards
  and tariffs), tracing and ServiceMonitor off, replicas and resources as in `values.yaml`.
- **Per-environment values are not committed.** `global.imageRegistry`, `ingress.host`,
  `secrets.keyVault.{name,tenantId,clientId}` and `azure.{postgresHost,redisHost,eventHubsNamespace}`
  are empty in `values-azure.yaml`, and the render fails with a `required` message naming each one
  until it is set (they are Terraform outputs; ArgoCD supplies them in Task 10). A wrong placeholder
  that renders is worse than a render that refuses.
- **Environment values go through `tpl`** (`templates/_service.tpl`), so `values-azure.yaml` builds
  `DB_URL` from `azure.postgresHost` and `OCPI_BASE_URL` from `ingress.host` in one place. Plain strings
  (all of `values.yaml`) render unchanged.
- **Images:** `global.imageRegistry` + `global.imageTag` give `<registry>/chargeflow-<service key>:<tag>`
  and `services.*.image` is ignored. Setting only one of the two fails the render instead of silently
  falling back to the local `chargeflow/<module>:dev` images. The tag lives in
  `deploy/azure/image-tag.yaml` (placeholder `bootstrap`), which CI rewrites on promotion (Task 10).
- **Ingress:** two Ingress objects on the one host, both with TLS Secret `chargeflow-tls`:
  `chargeflow` routes `/api`, `/swagger-ui.html` (Exact), `/swagger-ui`, `/v3/api-docs` to
  api-dashboard, `/ocpi` to ocpi-service and `/admin` to session-service (role `admin` is enforced
  there, ADR 0010); `chargeflow-ocpp` routes `/ocpp` to ocpp-gateway with
  `nginx.ingress.kubernetes.io/proxy-read-timeout` and `proxy-send-timeout` of 3600 s (an OCPP
  WebSocket idles between heartbeats far longer than NGINX's 60 s default; the upgrade itself needs no
  annotation). The route list is fixed in the template: no catch-all `/`, no default backend, so
  `/actuator/**` (open by design, ADR 0010), Grafana and Argo CD are not reachable from outside.
  `/swagger-ui` is in the list because `/swagger-ui.html` redirects to `/swagger-ui/index.html`.
  api-dashboard's static dashboard page is not exposed: behind the token auth it would not work (its
  `fetch` calls send no token); use `kubectl port-forward` for it.
  Only `chargeflow` carries `cert-manager.io/cluster-issuer: letsencrypt`, so exactly one Certificate
  owns the shared Secret.
- **Key Vault sync:** with `secrets.keyVault.enabled` the chart renders a `SecretProviderClass`
  (`secrets-store.csi.x-k8s.io/v1`, provider `azure`, `usePodIdentity: "false"`, `clientID`,
  `keyvaultName`, `tenantId`) and the ServiceAccount `chargeflow` annotated with
  `azure.workload.identity/client-id`; every Deployment runs as that ServiceAccount, gets the pod label
  `azure.workload.identity/use: "true"`, mounts its token (`automountServiceAccountToken: true`; without
  Key Vault it stays `false`) and mounts the CSI volume read-only at `/mnt/secrets-store`. The
  container security context (`readOnlyRootFilesystem`, non-root, no capabilities) is unchanged.

### Secret flow

```
Key Vault secrets (written by Terraform / the operator)
  -> Secrets Store CSI driver, workload identity of ServiceAccount chargeflow/chargeflow
  -> SecretProviderClass chargeflow-backends (secretObjects)
  -> Kubernetes Secret chargeflow-backends
  -> secretKeyRef env of the services
```

| Key Vault secret = Secret key | Content | Env | Services |
|---|---|---|---|
| `db-password` | Postgres password | `DB_PASSWORD` (chart's `db.existingSecret`/`db.secretKey`) | session, billing, api-dashboard, ocpi, anomaly |
| `redis-key` | Managed Redis access key | `SPRING_DATA_REDIS_PASSWORD` | ocpp-gateway, session, api-dashboard, ocpi |
| `kafka-jaas` | `org.apache.kafka.common.security.plain.PlainLoginModule required username="$ConnectionString" password="<Event Hubs connection string>";` | `SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG` | ocpp-gateway, session, billing, anomaly |
| `api-token-sha256` | SHA-256 hex of the operator token (roles `admin,read`) | `AUTH_TOKENS_0_SHA256` | session, api-dashboard |
| `ocpi-token-sha256` | SHA-256 hex of the OCPI partner token (role `read`) | `AUTH_TOKENS_0_SHA256` | ocpi |

`DB_PASSWORD` only works because the dev profile does not pin the password: the five database
services' `application-dev.yml` read `spring.datasource.password: ${DB_PASSWORD:chargeflow}` (a literal
`chargeflow` there would beat the base file's `${DB_PASSWORD:}` and silently ignore `db-password`, since
`DB_PASSWORD` is a placeholder name, not a property name). `DevProfileDbPasswordTest` in session-service
guards all five files. Variables named after the property (`SPRING_*`) always beat config files, so they
cannot be pinned this way; the other placeholder names (`DB_URL`, `DB_USER`, `REDIS_HOST`, `REDIS_PORT`,
`KAFKA_BOOTSTRAP_SERVERS`, `AUTH_*`, `STATION_AUTH_ENABLED`, `OCPI_BASE_URL`) are not set literally in any
profile file.

The Anthropic key of the optional explainer (ADR 0014) is not part of it: anomaly-service keeps reading
the optional Secret `anthropic`, key `api-key`. The Secret `chargeflow-backends` exists only while a pod
mounts the CSI volume; on the first rollout a container may show `CreateContainerConfigError` for a few
seconds until the first mount has created it, then the kubelet starts it. Env variables are read at
container start, so a rotated Key Vault secret needs a rollout restart (the `checksum/config`
annotation covers the ConfigMap only). If the workload identity or its Key Vault access is wrong
(client id, federation subject, missing `Key Vault Secrets User`, wrong vault or secret name), every pod
hangs in `ContainerCreating` with `FailedMount` events: `kubectl -n chargeflow describe pod <pod>` shows
the CSI driver's error. The synced Secret also disappears when no pod mounts the volume (for example
everything scaled to 0), and comes back with the first pod that mounts it.

### Environment names (non-secret, `values-azure.yaml`)

| Env | Value | Bound to |
|---|---|---|
| `KAFKA_BOOTSTRAP_SERVERS` | `<azure.eventHubsNamespace>.servicebus.windows.net:9093` | the services' `spring.kafka.bootstrap-servers: ${KAFKA_BOOTSTRAP_SERVERS:...}` (the existing placeholder, so no second variable for the same setting) |
| `SPRING_KAFKA_PROPERTIES_SECURITY_PROTOCOL` | `SASL_SSL` | `spring.kafka.properties[security.protocol]` |
| `SPRING_KAFKA_PROPERTIES_SASL_MECHANISM` | `PLAIN` | `spring.kafka.properties[sasl.mechanism]` |
| `SPRING_KAFKA_PROPERTIES_CONNECTIONS_MAX_IDLE_MS`, `..._METADATA_MAX_AGE_MS` | `180000` | Microsoft's recommended client values for Event Hubs (unverified here) |
| `SPRING_KAFKA_ADMIN_AUTO_CREATE` | `false` | `spring.kafka.admin.auto-create` (see below) |
| `REDIS_HOST`, `REDIS_PORT` | `<azure.redisHost>`, `10000` | the services' `spring.data.redis.host/port` placeholders |
| `SPRING_DATA_REDIS_SSL_ENABLED` | `true` | `spring.data.redis.ssl.enabled` |
| `DB_URL` | `jdbc:postgresql://<azure.postgresHost>:5432/chargeflow?sslmode=require&currentSchema=<schema>` (api-dashboard: `?sslmode=require&readOnlyMode=always`) | `spring.datasource.url` |
| `AUTH_ENABLED`, `AUTH_TOKENS_0_NAME`, `AUTH_TOKENS_0_ROLES` | `true`, `operator`, `admin,read` (ocpi-service: `partner`, `read`) | `chargeflow.auth.*` of session-service, api-dashboard, ocpi-service (ADR 0010) |
| `STATION_AUTH_ENABLED` | `true` | ocpp-gateway `chargeflow.gateway.station-auth.enabled` (OCPP security profile 1) |
| `OCPI_BASE_URL` | `https://<ingress.host>` | ocpi-service `chargeflow.ocpi.base-url` (absolute URLs in OCPI responses) |

Spring Boot binds an environment variable under a `Map` property with the remaining underscores as
dots and lower case, so `SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG` becomes the client key
`sasl.jaas.config` and merges with the yml's `spring.kafka.producer.properties` (`enable.idempotence`).
This is proved, not assumed: `session-service/.../config/EventHubsEnvBindingTest` loads the real
`application.yml` with these variables as a `SystemEnvironmentPropertySource` and asserts the producer,
consumer and admin client configurations and the Redis properties; replacing the source by a plain
`MapPropertySource` (no env-name mapping) makes it fail.

### What the services must not do on Event Hubs

- **Create topics.** ocpp-gateway, session-service, billing-service and anomaly-service declare
  `NewTopic` beans, which Spring's `KafkaAdmin` sends to the broker at startup. On Azure the event hubs
  are created by Terraform (Task 9, one per topic of `Topics.java` including the `.dlt` topics), and
  `SPRING_KAFKA_ADMIN_AUTO_CREATE=false` (Spring Boot's own `spring.kafka.admin.auto-create`, default
  `true`, so kind and docker-compose are unchanged) stops the request. No other startup topic creation
  exists: no main code uses `AdminClient` or `KafkaAdmin` directly (only a test does).
- **Use Kafka transactions.** None today (no `transaction-id-prefix`, no `KafkaTransactionManager`,
  no `read_committed`); Microsoft lists transactions as preview on Premium/Dedicated only. Keep it that
  way: delivery guarantees rest on the billing outbox and the consumers' own handling of redelivery
  (ADR 0003, 0004, 0008), not on Kafka transactions.
- **Rely on broker-side topic configuration** (compaction, retention per topic): set in Terraform or not
  at all.

### Kafka on Event Hubs: risk and fallback

Unverified from here (decision 3): idempotent producers (`enable.idempotence: true`, `acks=all`),
consumer groups with manual offset commits, `pause()`/`resume()` and the partition counts on Event Hubs
Standard. Task 11's smoke test on real Azure is the proof. If it fails, the fallback keeps the chart
and changes only values: deploy `chargeflow-infra`'s Kafka StatefulSet on AKS (its topic-init Job
included), point `KAFKA_BOOTSTRAP_SERVERS` at `kafka:19092`, drop the four `SPRING_KAFKA_PROPERTIES_*`
and `SPRING_KAFKA_ADMIN_AUTO_CREATE` variables and the `kafka-jaas` secretEnv entries. If only
idempotence is the problem, `SPRING_KAFKA_PRODUCER_PROPERTIES_ENABLE_IDEMPOTENCE=false` is the smaller
step (the consumers must handle redelivery anyway, ADR 0003, 0008; check that before relying on it).

### Redis

Azure Managed Redis, not Azure Cache for Redis: per the plan (decision 2), Azure Cache for Redis can no
longer be created by existing customers since 2026-10-01 and retires on 2028-09-30, as stated in
Microsoft's retirement FAQ. These dates are taken from the plan and not re-checked here; verify them
before Task 9. Managed Redis listens with TLS on port 10000; the services use access-key auth
(`SPRING_DATA_REDIS_PASSWORD`). Its persistence differs from the AOF of the kind StatefulSet (plan
decision 14: fix the Redis transaction counter before Task 11).

### Terraform foundation (Task 8)

`deploy/terraform` (README there) creates the cloud side the chart expects; validated statically only
(fmt, validate, tflint, checkov in `.github/workflows/terraform.yml`), against azurerm 4.81.0.

- **Network: Azure CNI overlay powered by Cilium.** Nodes take addresses from a /22 subnet, pods from
  an overlay CIDR (192.168.0.0/16) outside the VNet, so the VNet does not have to be sized for pods
  and the delegated Postgres subnet and the private-endpoint subnet fit next to the nodes in one /16.
  Cilium is both data plane and network-policy engine (no separate Calico/NPM install). Task 9's
  private DNS zones (`<prefix>.private.postgres.database.azure.com`, `privatelink.redis.azure.net`,
  `privatelink.servicebus.windows.net`) are created and linked here, so Task 9 only adds servers and
  private endpoints.
- **AKS Free tier**, two `Standard_D2s_v5` nodes in one system pool, no autoscaler: no uptime SLA and no
  user pool, accepted for the demo's cost. Public API server with an optional allow-list
  (`aks_authorized_ip_ranges`), local accounts kept (no kubelogin dependency for kubectl and the addons
  root).
- **Key Vault in RBAC mode**, not access policies: access is ordinary Azure role assignments
  (`Key Vault Secrets User` for the workload identity, `Key Vault Secrets Officer` for whoever runs
  Terraform), the same model as ACR (`AcrPull` kubelet, `AcrPush` GitHub). Purge protection is on by
  default; the vault then outlives `terraform destroy` as soft-deleted for 7 days.
- **Two federated identities, no client secrets**: the workload identity trusts the cluster's OIDC
  issuer for `system:serviceaccount:chargeflow:chargeflow`; the GitHub identity trusts
  `token.actions.githubusercontent.com` for `repo:<owner>/<repo>:ref:refs/heads/main` only (pull
  requests cannot push images).
- **State** in a storage account outside the cluster's resource group, created by
  `scripts/azure-bootstrap.ps1`, Entra ID auth only (shared keys disabled).
- **A separate `addons` root later (Task 10)** for Argo CD and cert-manager: the Helm and Kubernetes
  providers need the cluster's endpoint and credentials at plan time, which do not exist before the
  first apply of this root. Configuring them from resources of the same root makes the first plan fail
  or silently use a stale kubeconfig; two roots applied in order keep each plan honest.
- Accepted checkov findings are skipped inline with their reason and listed in the README's "Known
  deviations" (cost-driven: Free tier, ACR Basic without Premium features, no Log Analytics; access:
  public API server and Key Vault endpoint).

## Consequences

- One chart for kind and Azure; the default values render byte-identical, guarded in CI by
  `scripts/helm-azure-check.ps1` and kubeconform over the Azure render.
- A forgotten per-environment value or registry/tag fails the render instead of deploying a broken app.
- The Kafka client settings are in environment variables, so the Event Hubs fallback is a values
  change, not a code change.
- Every pod mounts a service-account token and the CSI volume when Key Vault is on; with it off, pods
  keep `automountServiceAccountToken: false`.
- Task 9 must write the five Key Vault secrets with exactly the names above (the plan's Task 9 list
  predates `ocpi-token-sha256`) and the Postgres admin login must match `db.user` (`chargeflow`).
