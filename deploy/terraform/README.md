# deploy/terraform: Azure foundation

Terraform for ChargeFlow on Azure (plan Phase 3, ADR 0015). This root creates the foundation: network,
AKS, ACR, Key Vault and the two federated identities. The data services (PostgreSQL Flexible Server,
Azure Managed Redis, Event Hubs) are added to this root in Task 9; Argo CD and cert-manager live in a
separate `addons` root (Task 10) applied after the cluster exists. The full runbook will be
`docs/azure.md` (Task 11).

Nothing here has been applied by an agent: CI and agents only run the static checks below.

## What it creates

| Module | Resources |
|---|---|
| root | resource group `<prefix>-rg`, `random_string` suffix for globally unique names |
| `modules/network` | VNet `<prefix>-vnet` (10.40.0.0/16), subnets `aks` (/22), `postgres` (/24, delegated to `Microsoft.DBforPostgreSQL/flexibleServers`, `Microsoft.Storage` service endpoint), `private-endpoints` (/24); one NSG per subnet (the AKS one allows TCP 80/443 from the internet, nothing else is opened); private DNS zones linked to the VNet: `<prefix>.private.postgres.database.azure.com`, `privatelink.redis.azure.net`, `privatelink.servicebus.windows.net` |
| `modules/aks` | AKS `<prefix>-aks`: Free tier, one system pool of `node_count` x `node_vm_size` (Azure Linux), Azure CNI overlay powered by Cilium (pods 192.168.0.0/16, services 172.16.0.0/16), OIDC issuer + workload identity, Key Vault secrets provider (CSI driver, rotation every 2 min), web application routing (managed NGINX, ingress class `webapprouting.kubernetes.azure.com`), patch auto-upgrade; `Network Contributor` for the cluster identity on its subnet |
| `modules/acr` | ACR Basic `<prefix>acr<suffix>`, admin user off; `AcrPull` for the kubelet identity, `AcrPush` for the GitHub identity |
| `modules/keyvault` | Key Vault `<prefix>-kv-<suffix>`, RBAC authorization, soft delete 7 days, purge protection on; `Key Vault Secrets Officer` for whoever runs Terraform, `Key Vault Secrets User` for the workload identity |
| `modules/identity` | user-assigned identity `<prefix>-workload` federated to the AKS issuer, subject `system:serviceaccount:chargeflow:chargeflow`; user-assigned identity `<prefix>-github` federated to `https://token.actions.githubusercontent.com`, subject `repo:<github_repository>:ref:refs/heads/main`; audience `api://AzureADTokenExchange` for both |

The namespace `chargeflow` and ServiceAccount `chargeflow` match the chart (`values.yaml`
`secrets.keyVault.serviceAccountName`) and the namespace Argo CD deploys to (Task 10); they are the
variables `workload_namespace` / `workload_service_account`.

## Variables

| Name | Default | Notes |
|---|---|---|
| `location` | `westeurope` | every resource |
| `name_prefix` | `chargeflow` | 3-12 chars, lowercase, digits, hyphens |
| `node_vm_size` | `Standard_D2s_v5` | 2 vCPU / 8 GiB, not burstable: two nodes carry the six services, the add-ons and a rolling update |
| `node_count` | `2` | fixed size, no autoscaler |
| `kubernetes_version` | `null` | AKS default of the region |
| `aks_authorized_ip_ranges` | `[]` | API server allow-list; set it to your IP |
| `github_repository` | `wiznick79/ChargeFlow` | OIDC subject `repo:<owner>/<repo>:ref:refs/heads/main` |
| `workload_namespace`, `workload_service_account` | `chargeflow`, `chargeflow` | federation subject of the chart's pods |
| `key_vault_purge_protection_enabled` | `true` | see Destroy |
| `key_vault_soft_delete_retention_days` | `7` | 7-90, fixed at creation |
| `vnet_address_space` | `10.40.0.0/16` | must not overlap the pod/service CIDRs |
| `tags` | project, managed-by | |

`terraform.tfvars.example` lists them; a real `terraform.tfvars` is git-ignored.

## Outputs

None is secret. The chart's Azure values (`deploy/helm/chargeflow/values-azure.yaml`) and the GitHub
variables take them as follows:

| Output | Used as |
|---|---|
| `acr_login_server` | `global.imageRegistry` |
| `key_vault_name` | `secrets.keyVault.name` |
| `tenant_id` | `secrets.keyVault.tenantId`; GitHub variable `AZURE_TENANT_ID` |
| `workload_identity_client_id` | `secrets.keyVault.clientId` |
| `github_oidc_client_id` | GitHub variable `AZURE_CLIENT_ID` (Task 10) |
| `subscription_id` | GitHub variable `AZURE_SUBSCRIPTION_ID` |
| `aks_name`, `resource_group` | `az aks get-credentials -g <resource_group> -n <aks_name>` |
| `acr_name`, `aks_oidc_issuer_url`, `key_vault_id`, `location`, `name_suffix` | Task 9/10 and diagnostics |
| `vnet_id`, `aks_subnet_id`, `postgres_subnet_id`, `private_endpoints_subnet_id`, `private_dns_zone_ids` (`postgres`, `redis`, `eventhubs`) | Task 9: the flexible server goes into `postgres_subnet_id` with the `postgres` zone; Managed Redis and Event Hubs get private endpoints in `private_endpoints_subnet_id` registered in the `redis` / `eventhubs` zones |

## State backend

State is in Azure Blob Storage, backend `azurerm` with Entra ID auth. `versions.tf` declares an empty
`backend "azurerm" {}`; the values are passed at `init` and never committed.

`scripts/azure-bootstrap.ps1` (pwsh 7 + az CLI, logged in) creates, in a separate resource group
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

The state will contain the generated Postgres password once Task 9 lands (plan decision 4), which is
why the account is private to Entra principals with a data-plane role.

## Order of operations

1. `az login`, `az account set -s <subscription>`.
2. `pwsh scripts/azure-bootstrap.ps1` once per subscription.
3. `terraform init` with the printed flags, then `terraform plan` / `terraform apply` in this
   directory (operator only; agents never run plan or apply).
4. Task 9 data services and Key Vault secrets (same root), Task 10 `addons` root, chart values from the
   outputs. The end-to-end runbook is `docs/azure.md` (Task 11).

Key Vault RBAC role assignments take a few minutes to propagate; if a secret write right after the first
apply fails with 403, re-run `terraform apply`.

## Destroy

`terraform destroy` removes everything this root created, but:

- with `key_vault_purge_protection_enabled = true` (default) the vault is only **soft-deleted** and
  its name stays taken for `key_vault_soft_delete_retention_days` (7). It cannot be purged early.
  Destroy also removes the `random_string` suffix, so the next apply creates a vault (and registry)
  under a new name and the old vault simply expires; if a vault with the same name is still
  soft-deleted, the provider recovers it instead (`recover_soft_deleted_key_vaults = true`). Set the
  variable to `false` before the first apply for a throwaway environment; it cannot be turned off later.
- the state storage (`<prefix>-tfstate-rg`) is not part of this root and stays; delete that group by
  hand when you are done for good.
- AKS's node resource group (`MC_...`) is removed by Azure together with the cluster.

## Static checks (CI: `.github/workflows/terraform.yml`)

Same commands locally through Docker, from the repository root (no credentials needed):

```powershell
$tf = 'hashicorp/terraform:1.17.2'
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform $tf fmt -check -recursive
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform $tf init -backend=false -input=false -lockfile=readonly
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform $tf validate
docker run --rm -v "${PWD}:/repo" -w /repo/deploy/terraform --entrypoint sh ghcr.io/terraform-linters/tflint:v0.66.0 `
  -c 'tflint --init --config "$PWD/.tflint.hcl" && tflint --recursive --config "$PWD/.tflint.hcl"'
docker run --rm -v "${PWD}:/repo" -w /repo bridgecrew/checkov:3.4.12 -d deploy/terraform --framework terraform `
  --config-file deploy/terraform/.checkov.yaml
```

`.terraform.lock.hcl` is committed (azurerm 4.81.0, random 3.9.1, hashes for linux_amd64,
windows_amd64 and darwin_arm64). After changing a provider version, regenerate it with
`terraform providers lock -platform=linux_amd64 -platform=windows_amd64 -platform=darwin_arm64`.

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
| tflint `azurerm_resources_missing_prevent_destroy` | Key Vault | Disabled: `terraform destroy` is how the demo stops costing money; soft delete + purge protection protect the vault's data |
