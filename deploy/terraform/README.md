# deploy/terraform: Azure foundation and data services

Terraform for ChargeFlow on Azure (plan Phase 3, ADR 0015). This root creates the foundation (Task 8:
network, AKS, ACR, two Key Vaults, the three federated identities) and the data services (Task 9, `data.tf`:
PostgreSQL Flexible Server, Azure Managed Redis, Event Hubs, and the Key Vault secrets that come from them).
Argo CD lives in a separate root, [`addons/`](#addons-root-argo-cd) (Task 10, ADR 0016), applied after
this one; Argo CD then syncs cert-manager, the ClusterIssuer and the chart from `deploy/argocd`.
The end-to-end runbook is [`docs/azure.md`](../../docs/azure.md); `scripts/azure-deploy.ps1` automates it
(foundation, secrets, addons, images, waits, teardown; run for real on 2026-12-05, deploy and a clean teardown;
what it did not exercise is listed in that section).

Nothing here has been applied by an agent: CI and agents only run the static checks below.

## What it creates

| Module | Resources |
|---|---|
| root | resource group `<prefix>-rg`, `random_string` suffix for globally unique names |
| `modules/network` | VNet `<prefix>-vnet` (10.40.0.0/16), subnets `aks` (/22), `postgres` (/24, delegated to `Microsoft.DBforPostgreSQL/flexibleServers`, `Microsoft.Storage` service endpoint), `private-endpoints` (/24); one NSG per subnet (the AKS one allows TCP 80/443 from the internet, nothing else is opened); private DNS zones linked to the VNet: `<prefix>.private.postgres.database.azure.com`, `privatelink.redis.azure.net`, `privatelink.servicebus.windows.net` |
| `modules/aks` | AKS `<prefix>-aks`: Free tier, one system pool of `node_count` x `node_vm_size` (Azure Linux), Azure CNI overlay powered by Cilium (pods 192.168.0.0/16, services 172.16.0.0/16), OIDC issuer + workload identity, Key Vault secrets provider (CSI driver, rotation every 2 min), web application routing (managed NGINX, ingress class `webapprouting.kubernetes.azure.com`), patch auto-upgrade; control-plane identity: user-assigned `<prefix>-aks-control-plane` with `Network Contributor` on the AKS subnet, assigned **before** the cluster is created (a system-assigned identity could only get the role after the cluster exists); kubelet identity created by AKS (AcrPull) |
| `modules/acr` | ACR Basic `<prefix>acr<suffix>`, admin user off; `AcrPull` for the kubelet identity, `AcrPush` for the GitHub identity |
| `modules/keyvault` (twice) | Key Vault `<prefix>-kv-<suffix>` (`module.keyvault`, the main vault the services read) and the **db-admin vault** `<prefix>-dbkv-<suffix>` (`module.keyvault_db_admin`, read only by the `db-roles` Job, [ADR 0022](../../docs/adr/0022-db-admin-identity.md)); each with RBAC authorization, soft delete 7 days, purge protection on, `Key Vault Secrets Officer` for whoever runs Terraform; `Key Vault Secrets User` for the workload identity on the main vault and for the db-admin identity on the db-admin vault, nothing crosswise |
| `modules/identity` | user-assigned identity `<prefix>-workload` federated to the AKS issuer, subject `system:serviceaccount:chargeflow:chargeflow` (the services); user-assigned identity `<prefix>-db-admin` federated to the AKS issuer, subject `system:serviceaccount:chargeflow:chargeflow-db-admin` (the `db-roles` Job only, ADR 0022); user-assigned identity `<prefix>-github` federated to `https://token.actions.githubusercontent.com`, subject `repo:<github_repository>:ref:refs/heads/main`; audience `api://AzureADTokenExchange` for all three |
| root `data.tf` | `time_sleep.key_vault_rbac` and `time_sleep.db_admin_key_vault_rbac` (120 s after the `Key Vault Secrets Officer` assignment on each vault; every secret write waits for its vault's, see Order of operations) |
| `modules/postgres` | PostgreSQL Flexible Server 16 `<prefix>-pg-<suffix>`, `B_Standard_B1ms` (Burstable), 32 GiB with auto-grow, 7 days of backups, no geo-redundant backup, no HA; private access only: VNet-integrated in the `postgres` subnet, A record in the `postgres` private DNS zone, `public_network_access_enabled = false`, no firewall rule; administrator login `chargeflow` (fixed: the chart's `db.user`), password from `random_password` (32 chars; its `keepers` rotated it once when ADR 0022 moved it); database `chargeflow` (UTF8; schemas `session`, `billing`, `ocpi`, `anomaly`, each owned by its service's role, ADR 0021); `zone` left to Azure and ignored afterwards; Key Vault secrets **`db-password-<role>`** (five service roles) in the main vault, and **`db-password`** plus a copy of each `db-password-<role>` in the db-admin vault |
| `modules/redis` | Azure Managed Redis `<prefix>-redis-<suffix>` (`azurerm_managed_redis`, native in azurerm 4.81.0), `Balanced_B0`, high availability on, AOF persistence (1 s), `public_network_access = "Disabled"`; default database: TLS only (`Encrypted`, port 10000), access-key auth on, clustering policy **`NoCluster`**, eviction `NoEviction`; private endpoint `<name>-pe` (subresource `redisEnterprise`) in `private-endpoints`, DNS zone group on `privatelink.redis.azure.net`; Key Vault secret **`redis-key`** (primary access key) |
| `modules/eventhubs` | Event Hubs namespace `<prefix>-eh-<suffix>`, Standard (Kafka endpoint on), 1 throughput unit, auto-inflate off, TLS 1.2 minimum, `public_network_access_enabled = false`, SAS on (Kafka SASL PLAIN); event hubs `ocpp.station-events`, `session.completed`, `billing.cdr-created` (6 partitions each) and their `.dlt` topics (1 partition each), retention 7 days each; namespace rule `listen-send` (listen + send, no manage); no consumer-group resources (Kafka creates its groups implicitly); private endpoint `<name>-pe` (subresource `namespace`) in `private-endpoints`, DNS zone group on `privatelink.servicebus.windows.net`; Key Vault secret **`kafka-jaas`** |

Why `NoCluster` for Redis: the services use Spring Data Redis as a standalone client
(`spring.data.redis.host/port`). With the provider default `OSSCluster` a standalone client gets `MOVED`
redirects; with `EnterpriseCluster` (single proxy endpoint) session-service's `StationCredentialSync`
fails, because it `RENAME`s `chargeflow:station-secrets:sync` onto `chargeflow:station-secrets` and
`RENAME` across hash slots is not one of the multi-key commands the Enterprise policy allows (`CROSSSLOT`).
`NoCluster` keeps everything on one shard like the kind Redis; it needs a size of 25 GB or less and
cannot be changed without recreating the database.

The partition counts are the ones of the services' `NewTopic` beans and of the infra chart's topic-init
Job (the three listeners run with `concurrency: 3`). On Standard the partition count of an event hub
cannot be changed after creation.

Every event hub keeps events for 7 days, the Standard maximum. Retention costs nothing extra on
Standard (event storage of 84 GB per throughput unit is included; Microsoft's "Event Hubs quotas and
limits"), and a consumer outage of more than a day (a weekend) must not lose events; a dead letter must
also survive until someone looks at it. A shorter retention per hub is a field of `local.event_hubs`.

### Postgres connections

`B_Standard_B1ms` allows `max_connections` 50, of which Azure reserves 15, leaving **35 user
connections** (Microsoft Learn, "Limits in Azure Database for PostgreSQL flexible server", Maximum
connections). Five services use the database, and Spring's default Hikari pool (10, all opened at
start) would need 50, or 100 while every Deployment surges at once during an Argo CD sync
(`maxSurge: 1`, one replica each). `values-azure.yaml` therefore caps every database service at
`SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE: "3"` and `SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE: "1"`
(shared anchor `x-db-pool`, asserted by `scripts/helm-azure-check.ps1`):
5 services x 3 x 2 (old and new pod) = **30 <= 35**, 15 in steady state, which leaves room for a
`psql` session. In the load tests session-service, the busiest, peaked at 3 active connections
(`docs/performance.md`); Flyway uses the same pool. A larger `postgres_sku_name` (B2s: 414 user connections) is the lever if the
pools have to grow.

### Key Vault secrets

**Main vault** (`key_vault_name`). The services' `SecretProviderClass` `chargeflow-backends` reads ten secrets
(`deploy/helm/chargeflow/values.yaml`, `secrets.keyVault.objects`), plus `simulator-seed` while the in-cluster
simulator is on (`simulator.enabled`, which `values-azure.yaml` turns on; ADR 0019). Terraform writes seven of
them, each from the module that owns the value:

| Secret | Written by | Content |
|---|---|---|
| `db-password-session`, `-billing`, `-ocpi`, `-anomaly`, `-dashboard` | `modules/postgres` | one generated password per service role (variable `service_roles`, [ADR 0021](../../docs/adr/0021-postgres-service-roles.md)); each service reads its own |
| `redis-key` | `modules/redis` | Managed Redis primary access key |
| `kafka-jaas` | `modules/eventhubs` | `org.apache.kafka.common.security.plain.PlainLoginModule required username="$ConnectionString" password="<listen-send connection string>";` |
| `api-token-sha256` | **operator** | SHA-256 hex of the operator API token (roles `admin,read`) |
| `ocpi-token-sha256` | **operator** | SHA-256 hex of the OCPI partner token (role `read`) |
| `demo-token-sha256` | **operator** | SHA-256 hex of the read-only demo token (role `read`, api-dashboard only; ADR 0018) |
| `simulator-seed` | **operator** | random 48-byte seed (base64) from which the in-cluster simulator and session-service derive the station secrets of `CF-001`..`CF-003`; needed only while `simulator.enabled` (ADR 0019, runbook step 4: it is sent to the vault by REST, not by `az keyvault secret set`) |

**db-admin vault** (`db_admin_key_vault_name`, [ADR 0022](../../docs/adr/0022-db-admin-identity.md)). Read only
by the `db-roles` Job, as the db-admin identity, through the SecretProviderClass `chargeflow-db-admin`, which
syncs no Kubernetes Secret. Everything in it is written by `modules/postgres`:

| Secret | Content |
|---|---|
| `db-password` | the generated administrator password; no service pod can mount it or reach this vault |
| `db-password-session`, `-billing`, `-ocpi`, `-anomaly`, `-dashboard` | copies of the main vault's role passwords, from the same `random_password`; the `db-roles` Job sets them in Postgres on every Argo CD sync |

Why a second vault and not secret-scoped role assignments: the services' identity needs `Secrets User` on
the whole main vault, because the operator-made secrets do not exist when Terraform runs. A vault-wide role
would also cover `db-password` if it lived there.

### Operator secrets

The three token hashes are deliberately **not** Terraform resources: they would have to enter as
variables and would then sit in the plan and the state. The operator generates each token, keeps the
token itself outside Azure (it is what clients send), and stores only its SHA-256 hex in the vault after
the first apply (documented here, run by the operator; Task 11 runbook):

```powershell
az keyvault secret set --vault-name <key_vault_name> --name api-token-sha256  --value <sha256-hex-of-operator-token>
az keyvault secret set --vault-name <key_vault_name> --name ocpi-token-sha256 --value <sha256-hex-of-ocpi-partner-token>
az keyvault secret set --vault-name <key_vault_name> --name demo-token-sha256 --value <sha256-hex-of-demo-token>
```

(The runbook, step 4, does this with hidden prompts so no token is typed on a command line.) Until all
three exist, every pod that mounts the CSI volume hangs in `ContainerCreating` (`FailedMount`:
secret not found), so set them before Argo CD syncs the chart. The caller needs `Key Vault Secrets
Officer` on the vault (granted to whoever ran Terraform).

The namespace `chargeflow` and ServiceAccount `chargeflow` match the chart (`values.yaml`
`secrets.keyVault.serviceAccountName`) and the namespace Argo CD deploys to (Task 10); they are the
variables `workload_namespace` / `workload_service_account`. The Job's ServiceAccount `chargeflow-db-admin`
(`db.serviceRoles.keyVault.serviceAccountName`) is the variable `db_admin_service_account`.

## Variables

| Name | Default | Notes |
|---|---|---|
| `location` | `westeurope` | every resource |
| `name_prefix` | `chargeflow` | 3-12 chars, lowercase, digits, hyphens |
| `node_vm_size` | `Standard_D2s_v5` | 2 vCPU / 8 GiB, not burstable: two nodes carry the six services, the add-ons and a rolling update |
| `node_count` | `2` | fixed size, no autoscaler |
| `kubernetes_version` | `null` | AKS default of the region |
| `aks_authorized_ip_ranges` | `[]` | API server allow-list; set it to your IP (`scripts/azure-deploy.ps1` passes your current public IPv4 when this file leaves it unset) |
| `github_repository` | `wiznick79/ChargeFlow` | OIDC subject `repo:<owner>/<repo>:ref:refs/heads/main` |
| `github_oidc_subject` | `null` | Exact subject to trust instead of the default form; needed when the repository uses GitHub's immutable subject format (`<sub_claim_prefix>:ref:refs/heads/main`) |
| `workload_namespace`, `workload_service_account` | `chargeflow`, `chargeflow` | federation subject of the chart's service pods |
| `db_admin_service_account` | `chargeflow-db-admin` | federation subject of the `db-roles` Job (ADR 0022); must differ from `workload_service_account` |
| `key_vault_purge_protection_enabled` | `true` | both vaults; see Destroy |
| `key_vault_soft_delete_retention_days` | `7` | 7-90, fixed at creation |
| `vnet_address_space` | `10.40.0.0/16` | must not overlap the pod/service CIDRs |
| `postgres_sku_name` | `B_Standard_B1ms` | cost lever: Burstable 1 vCore / 2 GiB |
| `postgres_storage_mb` | `32768` | cost lever: smallest size; auto-grow is on and storage never shrinks |
| `postgres_backup_retention_days` | `7` | 7-35; 7 is the minimum |
| `redis_sku_name` | `Balanced_B0` | cost lever: smallest Managed Redis SKU; `NoCluster` needs 25 GB or less; Managed Redis cannot scale down |
| `redis_high_availability_enabled` | `true` | cost lever: `false` drops the SLA and all persistence (needs `redis_persistence = "none"`); changing it recreates the instance (new access key, empty data) |
| `redis_persistence` | `aof` | `aof`, `rdb` (hourly) or `none`; see ADR 0015 on the transaction counter |
| `eventhubs_capacity` | `1` | cost lever: throughput units (1-40), auto-inflate off |
| `tags` | project, managed-by | |

Prices are not listed here on purpose (they change): look the SKUs up on the Azure pricing pages. The
running cost of an idle demo is driven by the two AKS nodes, the Postgres compute, the Managed Redis
SKU and the Event Hubs throughput units; storage and private endpoints are small in comparison.

`terraform.tfvars.example` lists them; a real `terraform.tfvars` is git-ignored.

Two demo examples hold the configuration of an on-demand demo deployment (copy each to `terraform.tfvars`
in its directory): `demo.tfvars.example` here (`location = "polandcentral"`,
`node_vm_size = "Standard_B2s_v2"`, purge protection off, the `github_oidc_subject` placeholder, and a
comment on the Azure for Students region policy and quota seen in the first real apply) and
`addons/demo.tfvars.example` (`acme_server = "production"`, so the first certificate is trusted;
[ADR 0018](../../docs/adr/0018-azure-dashboard-access.md)).

## Outputs

None is secret: no output, in the root or in any module, carries a password, key or connection string
(those go straight into Key Vault inside the modules). The chart's Azure values
(`deploy/helm/chargeflow/values-azure.yaml`) get them through the addons root, which reads them from this
root's state (nobody copies them); the GitHub repository variables are set by hand from them:

| Output | Used as |
|---|---|
| `acr_login_server` | `global.imageRegistry`; GitHub variable `ACR_LOGIN_SERVER` |
| `key_vault_name` | `secrets.keyVault.name` |
| `tenant_id` | `secrets.keyVault.tenantId`; GitHub variable `AZURE_TENANT_ID` |
| `workload_identity_client_id` | `secrets.keyVault.clientId` |
| `db_admin_key_vault_name` | `db.serviceRoles.keyVault.name` (ADR 0022) |
| `db_admin_identity_client_id` | `db.serviceRoles.keyVault.clientId` (ADR 0022) |
| `github_oidc_client_id` | GitHub variable `AZURE_CLIENT_ID` (images.yml ACR push and promote) |
| `subscription_id` | GitHub variable `AZURE_SUBSCRIPTION_ID` |
| `aks_name`, `resource_group` | `az aks get-credentials -g <resource_group> -n <aks_name>` |
| `acr_name`, `aks_oidc_issuer_url`, `key_vault_id`, `location`, `name_suffix` | Task 9/10 and diagnostics |
| `postgres_fqdn` | `azure.postgresHost` |
| `redis_host` | `azure.redisHost` (port 10000 is fixed in `values-azure.yaml`) |
| `eventhubs_namespace` | `azure.eventHubsNamespace` (name without domain) |
| `vnet_id`, `aks_subnet_id`, `postgres_subnet_id`, `private_endpoints_subnet_id`, `private_dns_zone_ids` (`postgres`, `redis`, `eventhubs`) | the data modules: the flexible server goes into `postgres_subnet_id` with the `postgres` zone; Managed Redis and Event Hubs get private endpoints in `private_endpoints_subnet_id` registered in the `redis` / `eventhubs` zones |

The three host names resolve to private addresses inside the VNet only; from a laptop they do not
connect (no public endpoint). Use `kubectl run` / `kubectl exec` in the cluster for diagnostics.

## State backend

State is in Azure Blob Storage, backend `azurerm` with Entra ID auth. `versions.tf` declares an empty
`backend "azurerm" {}`; the values are passed at `init` and never committed.

`scripts/azure-bootstrap.ps1` (pwsh 7.4+ + az CLI, logged in) creates, in a separate resource group
`<prefix>-tfstate-rg`, a storage account with HTTPS only, TLS 1.2 minimum, public blob access off,
**shared-key access off** (the backend's `use_azuread_auth = true` authenticates with Entra ID and never
needs an account key), blob versioning and 30 days of soft delete, the container `tfstate`, and gives
the caller `Storage Blob Data Contributor` on the account. It prints the init flags:

```powershell
pwsh scripts/azure-bootstrap.ps1            # -DryRun prints the az commands without running them
$env:ARM_SUBSCRIPTION_ID = '<subscription-id>'
terraform -chdir=deploy/terraform init `
  '-backend-config=storage_account_name=<account>' '-backend-config=container_name=tfstate' `
  '-backend-config=key=chargeflow.tfstate' '-backend-config=use_azuread_auth=true' `
  '-backend-config=tenant_id=<tenant-id>'
```

The state contains the generated Postgres password, the Managed Redis access keys and the Event Hubs
connection strings (sensitive attributes of their resources and of the Key Vault secrets; plan decision
4), which is why the account is private to Entra principals with a data-plane role. The three token
hashes never enter it (see Operator secrets).

## Order of operations

1. `az login`, `az account set -s <subscription>`.
2. `pwsh scripts/azure-bootstrap.ps1` once per subscription.
3. `terraform init` with the printed flags, then `terraform plan` / `terraform apply` in this
   directory (operator only; agents never run plan or apply).
   One apply creates the foundation and the data services. Inside it Terraform orders: resource group
   and network (subnets, private DNS zones and their VNet links) -> AKS control-plane identity and its
   subnet role -> AKS -> identities, ACR, the two Key Vaults and their role assignments; in parallel the
   Postgres server (needs the delegated subnet and the linked zone), Managed Redis and the Event Hubs
   namespace with its event hubs, then their private endpoints; the Key Vault secrets last, after
   `time_sleep.key_vault_rbac` and `time_sleep.db_admin_key_vault_rbac`. An existing deployment from before
   ADR 0022 also moves and rotates `db-password` here; apply the addons right after
   ([docs/azure.md](../../docs/azure.md), "Moving the administrator password"). Managed Redis alone can take up to ~45 minutes (the provider's create
   timeout).
4. Set the three operator secrets (`api-token-sha256`, `ocpi-token-sha256`, `demo-token-sha256`, see
   Operator secrets) **before** step 5: Argo CD syncs the chart right after the addons apply, and its
   pods hang in `ContainerCreating` until all three exist.
5. `addons` root: `terraform init` with the same flags but `key=chargeflow-addons.tfstate`, then
   `terraform apply` in `deploy/terraform/addons` (see [Addons root](#addons-root-argo-cd)).
6. GitHub repository **variables** (Settings > Secrets and variables > Actions > Variables; not
   secrets) from this root's outputs: `AZURE_CLIENT_ID` = `github_oidc_client_id`, `AZURE_TENANT_ID` =
   `tenant_id`, `AZURE_SUBSCRIPTION_ID` = `subscription_id`, `ACR_LOGIN_SERVER` = `acr_login_server`.
   The next push to `main` pushes the images to ACR and promotes their tag; until then the chart's pods
   show `ImagePullBackOff` on the placeholder tag `bootstrap`.
   The end-to-end runbook is `docs/azure.md` (Task 11).

**Key Vault RBAC propagation.** A role assignment can take several minutes to become effective, and a
secret write right after `Key Vault Secrets Officer` was granted fails with 403 in the meantime.
`time_sleep.key_vault_rbac` (hashicorp/time) waits 120 s after the assignment, and every
`azurerm_key_vault_secret` takes its vault id from that resource, so the writes start afterwards. The
sleep only runs on creation (and when the vault id changes). If a write still gets a 403 (propagation
took longer), re-run `terraform apply`; nothing else needs repair.

**AKS and the subnet role.** The cluster's control-plane identity gets `Network Contributor` on the AKS
subnet before the cluster is created, but the same propagation delay applies: if the first apply fails
on the cluster with `LinkedAuthorizationFailed` (the identity is not yet allowed to join the subnet),
wait a minute and re-run `terraform apply`.

### First-apply checks (Task 11 runbook)

- **Postgres connections** during the first Argo CD sync and every rollout: from a pod in the cluster,
  `psql "host=<postgres_fqdn> dbname=chargeflow user=chargeflow sslmode=verify-full sslrootcert=system" -c "select usename,
  application_name, state, count(*) from pg_stat_activity group by 1,2,3"`; the total must stay well
  under 35 (expected about 15 steady, up to 31 while all Deployments roll and the `db-roles` Job runs); `usename` shows the five `chargeflow_<role>` logins (ADR 0021). `FATAL: sorry, too many
  clients already` in a service log means the pools or the SKU must change (see Postgres connections).
- **Event Hubs private DNS:** from a pod, `nslookup <eventhubs_namespace>.servicebus.windows.net` must
  return a private address from the `private-endpoints` subnet (10.40.5.x by default) through a
  `privatelink.servicebus.windows.net` CNAME. If it resolves through `privatelink.eventhubs.azure.net`
  instead (Microsoft's partitioned DNS for newer namespaces), that zone has to be added to
  `modules/network` and to the private endpoint's DNS zone group.
- Likewise `nslookup <redis_host>` (`privatelink.redis.azure.net`, private address) and
  `nslookup <postgres_fqdn>` (the `<prefix>.private.postgres.database.azure.com` zone).

## Addons root (Argo CD)

`deploy/terraform/addons` (ADR 0016) is applied after this root, against the cluster it created. It
installs:

| Resource | What |
|---|---|
| `helm_release.argocd` | chart `argo-cd` 10.20.2 (Argo CD v3.6.3) in namespace `argocd`, all Services `ClusterIP`, no Dex, no notifications, Application health check restored for the app-of-apps sync waves |
| `helm_release.root_app` | chart `argocd-apps` 2.0.10: the Application `chargeflow-root` from `deploy/argocd/root-app.yaml` plus the environment values (below) |
| `kubernetes_manifest.default_ingress_controller` | imported `NginxIngressController` `default` of the web application routing add-on: DNS label annotation on its load balancer IP, so the public host is `<dns_label>.<location>.cloudapp.azure.com` |

Argo CD then syncs, from `deploy/argocd/apps`, cert-manager (wave -2), the ClusterIssuer `letsencrypt`
(wave -1) and the chart (wave 0).

**Environment values.** The root reads this root's outputs with `terraform_remote_state` (azurerm
backend, Entra ID auth) and passes `acr_login_server`, `key_vault_name`, `tenant_id`,
`workload_identity_client_id`, `db_admin_key_vault_name`, `db_admin_identity_client_id`, `postgres_fqdn`, `redis_host`, `eventhubs_namespace` and the computed
`ingress_host` to the root Application as Helm values; they end up as the chargeflow Application's
parameters. Nothing is copied into git or tfvars by hand.

**Providers.** helm 3.3.0 and kubernetes 3.6.0 are configured from `data.azurerm_kubernetes_cluster`
(the cluster's own `kube_config`; local accounts, ADR 0015), which is why this is a separate root: the
cluster must exist when they are configured at plan time. The addons state therefore contains the
cluster's client certificate and key and lives in the same private state account.

| Variable | Default | Notes |
|---|---|---|
| `state_storage_account_name` | (required) | the account printed by `scripts/azure-bootstrap.ps1` |
| `state_container_name`, `foundation_state_key` | `tfstate`, `chargeflow.tfstate` | where this root's state is |
| `acme_email` | (required) | Let's Encrypt contact; personal, so only in the git-ignored `terraform.tfvars` or `TF_VAR_acme_email` |
| `acme_server` | `staging` | `production` only after staging issued a certificate (ADR 0016: rate limits; then delete Secret `chargeflow/chargeflow-tls` to reissue); wait until the ClusterIssuer points at production before the certificate is requested (ordering in [docs/azure.md](../../docs/azure.md), the ACME switch). Demo deployments set `production` from the first apply (`addons/demo.tfvars.example`, ADR 0018), with staging as the fallback; after a failed issuance delete the Certificate `chargeflow/chargeflow-tls`, not only the Secret (cert-manager backoff; docs/azure.md, step 9) |
| `dns_label` | `null` = `chargeflow-<name_suffix>` | public host `<dns_label>.<location>.cloudapp.azure.com` |
| `argocd_chart_version`, `argocd_apps_chart_version` | `10.20.2`, `2.0.10` | checked 2026-12-01 |

Outputs: `ingress_host` (the public host, also `azure-smoke.ps1 -Host`), `dns_label`, `acme_server`,
`argocd_namespace`, `argocd_port_forward`. None is secret.

```powershell
terraform -chdir=deploy/terraform/addons init `
  '-backend-config=storage_account_name=<account>' '-backend-config=container_name=tfstate' `
  '-backend-config=key=chargeflow-addons.tfstate' '-backend-config=use_azuread_auth=true' `
  '-backend-config=tenant_id=<tenant-id>'
$env:TF_VAR_acme_email = '<your email>'
terraform -chdir=deploy/terraform/addons apply -var 'state_storage_account_name=<account>'
```

The web application routing add-on creates the `NginxIngressController` `default` shortly after the
cluster; if the addons plan fails to import it, wait a minute (`kubectl get nginxingresscontroller`) and
re-run.

### Argo CD access

Not exposed publicly. `kubectl -n argocd port-forward svc/argocd-server 8080:443`, then
`https://localhost:8080` (self-signed certificate). User `admin`; the initial password is generated by
Argo CD into the Secret `argocd/argocd-initial-admin-secret` and never read by Terraform:

```powershell
kubectl -n argocd get secret argocd-initial-admin-secret -o jsonpath='{.data.password}'   # base64
```

Change it after the first login (`argocd account update-password`) and delete that Secret. The repository
is public, so Argo CD needs no repository credentials; for a private fork the operator creates a
repository Secret with `kubectl`/`argocd repo add` (never a Terraform variable or a file in git).

## Destroy

`terraform destroy` of the **addons** root removes the root Application (without cascading: the child
apps and workloads stay) and Argo CD, and deletes the imported `NginxIngressController` `default` (the
add-on is expected to recreate it without the DNS label; unverified). Destroy this root to remove the
cluster with everything on it.

`terraform destroy` of this root removes everything it created, but:

- with `key_vault_purge_protection_enabled = true` (default) both vaults are only **soft-deleted** and
  their names stay taken for `key_vault_soft_delete_retention_days` (7). It cannot be purged early.
  Destroy also removes the `random_string` suffix, so the next apply creates a vault (and registry)
  under a new name and the old vault simply expires; if a vault with the same name is still
  soft-deleted, the provider recovers it instead (`recover_soft_deleted_key_vaults = true`). Set the
  variable to `false` before the first apply for a throwaway environment; it cannot be turned off later.
- the state storage (`<prefix>-tfstate-rg`) is not part of this root and stays; delete that group by
  hand when you are done for good.
- AKS's node resource group (`MC_...`) is removed by Azure together with the cluster.
- the Postgres server goes with its backups: there is no point-in-time restore after destroy. Take a
  `pg_dump` from inside the cluster first if the data matters.
- Managed Redis and Event Hubs data are gone too (persistence restores only into the same instance).
- the Key Vault secrets are deleted with the vault (soft-deleted with it). Destroying only a data
  module (`-target`) soft-deletes its secret (purge protection prevents purging it); the next apply
  recovers the soft-deleted secret and writes the new value (azurerm's `key_vault` feature default
  `recover_soft_deleted_secrets = true`, not overridden in `versions.tf`).
- the operator secrets were never in state and disappear with the vault.

## Static checks (CI: `.github/workflows/terraform.yml`)

Same commands locally through Docker, from the repository root (no credentials needed):

```powershell
$tf = 'hashicorp/terraform:1.17.2'
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform $tf fmt -check -recursive
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform $tf init -backend=false -input=false -lockfile=readonly
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform $tf validate
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform/addons $tf init -backend=false -input=false -lockfile=readonly
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform/addons $tf validate
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform --entrypoint sh ghcr.io/terraform-linters/tflint:v0.66.0 `
  -c 'tflint --init --config "$PWD/.tflint.hcl" && tflint --recursive --config "$PWD/.tflint.hcl"'
docker run --rm -v "${PWD}:/repo" -w /repo bridgecrew/checkov:3.4.12 -d deploy/terraform --framework terraform `
  --config-file deploy/terraform/.checkov.yaml
pwsh scripts/terraform-policy-check.ps1
pwsh scripts/argocd-check.ps1   # deploy/argocd + scripts/promote-tag.ps1 (job `gitops`)
```

tflint and checkov scan the addons root too (both run recursively over `deploy/terraform`). checkov has
no policies for `helm_release`, `kubernetes_manifest` or the data sources there, so it reports nothing
for it and nothing is skipped.

`scripts/terraform-policy-check.ps1` scans `modules/{postgres,redis,eventhubs}` and the root-level
`.tf` files and fails if a module is missing, if any resource sets public network access to anything but
the literal `false` / `"Disabled"`, if the flexible server lacks `delegated_subnet_id` (or sets it to
`null`) or an explicit `public_network_access_enabled = false`, if Managed Redis or the Event Hubs
namespace does not disable public access explicitly (their provider defaults are public), if an
`azapi_resource` lacks `publicNetworkAccess = "Disabled"`, or if a public IP, firewall rule or `ip_rule`
(including `dynamic "ip_rule"`) appears. `-ModulesRoot <dir>` (and `-RootDir`, default its parent)
checks a copy.

`.terraform.lock.hcl` is committed (azurerm 4.81.0, random 3.9.1, time 0.14.2, hashes for linux_amd64,
windows_amd64 and darwin_arm64). After changing a provider version, regenerate it with
`terraform providers lock -platform=linux_amd64 -platform=windows_amd64 -platform=darwin_arm64`.
`addons/.terraform.lock.hcl` is committed the same way (azurerm 4.81.0, helm 3.3.0, kubernetes 3.6.0,
same three platforms).

## Known deviations

Every checkov finding that is accepted is skipped inline (`#checkov:skip=ID:reason`) on the resource it
concerns; tflint has one rule disabled in `.tflint.hcl`.

| Check | Resource | Why |
|---|---|---|
| CKV_AZURE_170 | AKS | Free tier, no uptime SLA: cost (plan decision 2) |
| CKV_AZURE_115 | AKS | No private cluster: operator, CI and Argo CD bootstrap reach the API from outside the VNet without VPN/jump host |
| CKV_AZURE_6 | AKS | API server allow-list optional (`aks_authorized_ip_ranges`), the operator's IP is not known to the repo |
| CKV_AZURE_141 | AKS | Local accounts enabled: Entra-only access would require kubelogin for kubectl and the addons root |
| CKV_AZURE_117 | AKS | Platform-managed disk keys, no disk encryption set |
| CKV_AZURE_227 | AKS | No encryption at host: needs the subscription feature `Microsoft.Compute/EncryptionAtHost` registered first |
| CKV_AZURE_226 | AKS | Managed OS disks: Standard_D2s_v5 has no cache/temp disk for an ephemeral OS disk |
| CKV_AZURE_116 | AKS | No Azure Policy add-on: Gatekeeper pods on two small nodes; the chart enforces its pod security itself |
| CKV_AZURE_4 | AKS | No Container Insights (Log Analytics cost); the in-cluster Prometheus/Grafana stack (ADR 0007) |
| CKV_AZURE_232 | AKS | One system pool also runs the workloads: a user pool would be a third VM |
| CKV_AZURE_139 | ACR | Public network access: Basic has no private endpoint/firewall; Entra RBAC only, admin user off |
| CKV_AZURE_163 | ACR | No Defender vulnerability scanning: per-image cost |
| CKV_AZURE_164, 165, 166, 167, 233, 237 | ACR | Content trust, geo-replication, quarantine, retention, zone redundancy, dedicated data endpoints: all Premium only; Basic for cost |
| CKV_AZURE_189, CKV_AZURE_109, CKV2_AZURE_32 | Key Vault | Public endpoint, no default-deny ACL, no private endpoint: the operator writes secrets from outside the VNet; Entra RBAC on every request. Follow-up: private endpoint + operator IP rule |
| CKV_AZURE_160 | NSG rule | Port 80 open: Let's Encrypt HTTP-01 (plan decision 5); NGINX redirects to HTTPS |
| CKV2_AZURE_57 | Postgres | "Private endpoint" check: the server uses the other private mode, VNet integration (delegated subnet, private DNS zone, public access off); a VNet-integrated server cannot have a private endpoint |
| CKV_AZURE_136 | Postgres | No geo-redundant backup: second-region backup storage for a demo database; local backups with point-in-time restore stay |
| CKV_AZURE_228 | Event Hubs namespace | "Zone redundant": not a setting in azurerm 4.x (`zone_redundant` removed, absent from the 4.81.0 schema); Azure enables it itself in regions with availability zones |
| CKV_AZURE_41 | Key Vault secrets `db-password`, `db-password-<role>` (both vaults), `redis-key`, `kafka-jaas` | No expiration date: an expiry only means something with a rotation process behind it, and the demo has none; rotation is a manual operator step (new value, then `kubectl rollout restart`, ADR 0015) |
| (sizing, no check) | Postgres `B_Standard_B1ms` | 35 user connections (50 minus 15 reserved): the five database services cap Hikari at 3 (min idle 1) in `values-azure.yaml`, 5 x 3 x 2 during a full rolling sync = 30 <= 35; Spring's default would need up to 100. Watch the connections in the first sync (First-apply checks); the lever is `postgres_sku_name` |
| tflint `azurerm_resources_missing_prevent_destroy` | Key Vault | Disabled: `terraform destroy` is how the demo stops costing money; soft delete + purge protection protect the vault's data |
