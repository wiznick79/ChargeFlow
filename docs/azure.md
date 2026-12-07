# Running ChargeFlow on Azure: the runbook

> **The first real apply has been run** (2026-12-02, an Azure for Students subscription): foundation,
> data services, Argo CD, image promotion and a staging certificate were deployed, and the smoke test
> passed all 11 checks it had then; see
> [Results of the first real apply](#results-of-the-first-real-apply) for what differed and what needed a fix.
>
> **The demo dashboard has been run too** (2026-12-02, second apply): the page in a browser through the
> ingress with a production Let's Encrypt certificate, the read-only demo token, `scripts/azure-demo-traffic.ps1`
> with three stations, and smoke checks 18 and 19 all worked; see
> [Results of the second real apply](#results-of-the-second-real-apply-the-demo-dashboard)
> ([ADR 0018](adr/0018-azure-dashboard-access.md)). Still not run on Azure: the staging fallback of step 9
> and Let's Encrypt rate limits across many repeated deployments.
>
> **The in-cluster simulator has been run too** (2026-12-04, third apply, [ADR 0019](adr/0019-in-cluster-simulator.md)):
> three stations online with no laptop, and the smoke test passed beside it; see
> [Results of the third real apply](#results-of-the-third-real-apply-the-in-cluster-simulator). Not measured
> yet: Postgres and Event Hubs growth over days.
>
> **The one-command deploy has been run too** (2026-12-05, fourth apply): `scripts/azure-deploy.ps1` deployed
> and tore everything down cleanly; the two bugs it found are fixed. Not exercised: the rolling-upgrade cancel
> path, the images re-run path and the smoke test inside the wrapper; see
> [Results of the fourth real apply](#results-of-the-fourth-real-apply-the-wrapper).

This is the end-to-end order: state storage, the foundation and data services, the operator secrets,
Argo CD, the first image promotion, a station and a card, TLS, the smoke test, and showing the
dashboard with live demo traffic. The reference
material it builds on is [deploy/terraform/README.md](../deploy/terraform/README.md) (resources,
variables, outputs, destroy), [ADR 0015](adr/0015-azure-target.md) (Azure services, chart values,
secrets) and [ADR 0016](adr/0016-gitops-argocd.md) (Argo CD, promotion, ACME).

Commands are PowerShell 7.4+ from the repository root. `<...>` are values you fill in, mostly Terraform
outputs. To skip the typing, see [One-command deploy](#one-command-deploy-scriptsazure-deployps1).

## What gets built

```
GitHub Actions (push to main) --OIDC--> ACR  <--AcrPull-- AKS kubelet
        | promote commit (deploy/azure/image-tag.yaml)
        v
      git main  <--polls--  Argo CD (AKS, namespace argocd)
                              -> cert-manager -> ClusterIssuer letsencrypt -> chart chargeflow
Internet --443/80--> web application routing NGINX (AKS) --> /ocpp /api /ocpi /admin
                                                            + / /index.html /app.js /style.css (Exact)
AKS pods --private endpoints / VNet--> Postgres Flexible, Managed Redis, Event Hubs (Kafka)
AKS pods --workload identity + CSI--> Key Vault (10 secrets, 11 with the simulator) -> Secret chargeflow-backends
db-roles Job --own identity + CSI--> db-admin Key Vault (db-password + role copies), no Secret (ADR 0022)
AKS pods --TLS verify-full--> Postgres, each service as its own role (db-roles Job, ADR 0021)
In-cluster ingress to the pods: NGINX -> the four backends, station-simulator -> ocpp-gateway, nothing else
  (NetworkPolicies, ADR 0020; egress not restricted)
```

The diagram with every component is in [architecture.md](architecture.md#deployment-on-azure).

## One-command deploy: `scripts/azure-deploy.ps1`

The steps below are the reference. `scripts/azure-deploy.ps1` runs steps 2 to 10's deployment parts for you
(foundation, GitHub variables, AKS credentials, the Key Vault secrets, the ingress check, the addons, the image
workflow, the waits) and the whole [Teardown](#teardown), one phase per switch. It has run against Azure once,
deploy and teardown (see "Verified by a real run" below).

```powershell
pwsh scripts/azure-bootstrap.ps1                      # once per subscription (step 1), as before
pwsh scripts/azure-deploy.ps1 -Phase Init             # once: writes scripts/azure-deploy.local.json (git-ignored, no secrets)
pwsh scripts/azure-deploy.ps1 -Phase All -DryRun      # every command, secrets masked, nothing runs
$env:TF_VAR_acme_email = '<your email>'               # or it asks; never written anywhere
pwsh scripts/azure-deploy.ps1 -Phase All              # about 30 minutes, three hidden token prompts
pwsh scripts/azure-deploy.ps1 -Destroy                # addons, foundation, then the four GitHub variables
```

Phases: `Foundation`, `Secrets`, `Addons`, `Images`, `Wait`, `Info`, `All`. Run one alone to recover from a failure;
each looks at what exists and continues (a foundation apply that stopped on the Key Vault role wait is simply run
again). Before every apply it prints the plan counts and asks you to type a word; destroy asks for the resource
group name (`-Yes` skips the questions). It refuses to run when the active Azure subscription or tenant is not
the one in the local config, uses a separate kubeconfig (the path in the config, never `~/.kube/config`), reads the
ACME email from `TF_VAR_acme_email`, and applies the addons with `acme_server=production`. Prerequisites are those
of step 0 plus `gh` logged in; `deploy/terraform/terraform.tfvars` (git-ignored, from `demo.tfvars.example`) is
still yours to create first.

**AKS API server allow-list.** The foundation phase limits the API server to this machine's public IPv4 (`/32`,
looked up at `https://api.ipify.org`) by passing `TF_VAR_aks_authorized_ip_ranges` to Terraform. If
`terraform.tfvars` sets `aks_authorized_ip_ranges` on an uncommented line, the file decides and the wrapper adds
nothing. `-ApiServerIp 203.0.113.7,198.51.100.0/28` gives the ranges yourself (public IPv4 only, `/8` to `/32`);
`-AllowAnyApiServerIp` leaves the API server open to the internet as before. kubectl, the addons root and the
teardown talk to the API server from your machine: after your address changes, run `-Phase Foundation` again
(the plan shows the range change) before any other phase or `-Destroy`, or they time out. CI never talks to the
cluster, and the cluster's own traffic is not affected. (Not yet run against Azure.)

The secrets phase is the only human step: type or paste the three tokens from your password manager into the
hidden prompts. Each must be at least 32 characters with no whitespace and at least 12 different characters; let
the password manager generate 43+ random letters, digits, `-` and `_`. The services keep only an unsalted
SHA-256 and do not rate-limit attempts ([ADR 0010](adr/0010-authentication.md)), so the token's randomness is
the protection. They are hashed in memory and only the SHA-256 hex goes to Key Vault; `simulator-seed` is generated
in memory and sent by REST. Nothing secret is printed, written to a file, given to a child process in an
environment variable or shown by `-DryRun`. Names already in the vault are skipped (`-RotateSecrets` replaces the
four). After `-Phase Info` the script prints the station-credential and smoke commands (step 8 and 10;
Docker Desktop must be running for the k6 run).

Teardown does what Teardown 1, 2 and 5 describe: if the AKS delete runs past 15 minutes it cancels the platform
rolling upgrade (`az vmss rolling-upgrade cancel`) and deletes the cluster again, and only after a successful
destroy it deletes the four GitHub variables. It then lists what remains (the state storage account, the
soft-deleted vault).

**Verified by a real run** ([Results of the fourth real apply](#results-of-the-fourth-real-apply-the-wrapper)):
init, foundation, secrets (hidden prompts, hashing, the seed sent by REST), addons, wait, and the whole teardown
including the GitHub variable deletion and the "what remains" report. The plan-count, subscription-check and
readiness parsers read real output after two fixes found by that run.

**Not verified (only a real run can show):** the rolling-upgrade watcher's reaction (the hang is intermittent and
did not occur, so the watcher only polled and never acted); the recognition of the Key Vault role-wait failure;
`gh run rerun` of a run that already finished (the images phase was skipped because the registry already held
images); the wait phase on a rollout that starts from nothing (it only confirmed pods that were already up); and
that the whole `-Phase All` chain completes in about 30 minutes from a clean state. Exit codes are in the script's
help (`Get-Help ./scripts/azure-deploy.ps1 -Detailed`).

## 0. Prerequisites

| What | Why |
|---|---|
| An Azure subscription you may spend money in | Everything is pay-as-you-go; see [Cost](#cost) |
| Role **Owner** on the subscription, or **Contributor + User Access Administrator** (or Contributor + Role Based Access Control Administrator) | Terraform creates role assignments: `Network Contributor` (AKS control-plane identity on the AKS subnet), `AcrPull` (kubelet), `AcrPush` (GitHub identity), `Key Vault Secrets Officer` (you, on both vaults), `Key Vault Secrets User` (the workload identity on the main vault, the db-admin identity on the db-admin vault); `azure-bootstrap.ps1` assigns you `Storage Blob Data Contributor` on the state account. Contributor alone cannot write role assignments |
| Permission to create user-assigned managed identities with federated credentials | `modules/identity` (covered by Contributor) |
| az CLI, logged in | `az login`; nothing here logs in for you |
| Terraform **1.17.x** (validated with 1.17.2; `required_version = "~> 1.17"`) | Both roots; the provider lock files pin azurerm 4.81.0, random 3.9.1, time 0.14.2, helm 3.3.0, kubernetes 3.6.0 |
| PowerShell **7.4 or later** (a currently supported release; 7.4 is .NET 8) | the scripts (`#Requires -Version 7.4`): `azure-smoke.ps1` reads the WebSocket handshake status with .NET APIs that do not exist before .NET 7, so 7.2 (.NET 6) cannot run it |
| kubectl | diagnostics (Docker Desktop ships one; `az aks install-cli` also works) |
| Docker | `scripts/azure-smoke.ps1` runs k6 in a container; `scripts/azure-demo-traffic.ps1` builds the station simulator image and runs it locally (step 11) |
| Admin rights on the GitHub repository | repository variables, OIDC subject check, branch protection decision |
| Quota: **4 vCPUs of the DSv5 family** in the region (two `Standard_D2s_v5` nodes), plus room for one more node during a node image upgrade (`max_surge = 1`) | AKS creation fails with a quota error otherwise; see the check below |

Region: the default `location` is `westeurope`. Every check below assumes that; set `location` in
`deploy/terraform/terraform.tfvars` (git-ignored, copy from `terraform.tfvars.example`) before the
first apply if you choose another one. It cannot be changed later without recreating everything.

Demo configuration: `deploy/terraform/demo.tfvars.example` holds the values the first real apply needed on
an Azure for Students subscription (`location = "polandcentral"`, `node_vm_size = "Standard_B2s_v2"`, the
`github_oidc_subject` placeholder; see [Results](#results-of-the-first-real-apply) for why), and also sets
`key_vault_purge_protection_enabled = false` so a demo vault can be purged after teardown, and
`deploy/terraform/addons/demo.tfvars.example` sets `acme_server = "production"` (step 9). Copy each to
`terraform.tfvars` in the same directory (git-ignored) and fill in the placeholders. With
`polandcentral` replace `westeurope` in the checks below, and look for the B-series v2 (`Bsv2`) family
instead of `DSv5` in the quota list (two nodes plus one surge node: 6 vCPUs).

Checks before spending anything (run them yourself):

```powershell
az login
az account set --subscription '<subscription-id>'
az account show --query '{subscription:id, tenant:tenantId, user:user.name}' -o table

# DSv5 vCPU quota in the region (need >= 4 free, 6 to allow a surge node)
az vm list-usage --location westeurope --query "[?contains(name.value, 'DSv5')]" -o table
```

Managed Redis `Balanced_B0` with high availability and AOF must be offered in the region. This runbook
knows no CLI query for that; check Microsoft's Azure Managed Redis region availability page, or let the
first apply tell you (the error names the SKU). If `Balanced_B0`
with HA and AOF is not offered, pick another region or a larger SKU (`redis_sku_name`).

GitHub OIDC subject: the federated credential trusts exactly
`repo:<owner>/<repo>:ref:refs/heads/main` (`github_repository` variable, default `wiznick79/ChargeFlow`).
If the repository (or its organisation) customised the OIDC subject claim template, that subject never
matches and the ACR login in `images.yml` fails with `AADSTS70021`. Check:

```powershell
gh api repos/<owner>/<repo>/actions/oidc/customization/sub    # expect {"use_default":true}
```

If the answer also has `"use_immutable_subject": true` and a `sub_claim_prefix` (GitHub's newer format with
owner and repository ids, as on `wiznick79/ChargeFlow`), the token subject is
`<sub_claim_prefix>:ref:refs/heads/main`, not the default form. Set `github_oidc_subject` in
`terraform.tfvars` to exactly that string before the first apply, and confirm the real claim once with a
throwaway workflow that prints the decoded `sub` (never the token). If the template is customised in some
other way, reset it to the default or set `github_oidc_subject` to the customised form.

## 1. State storage

```powershell
$env:ARM_SUBSCRIPTION_ID = '<subscription-id>'
pwsh scripts/azure-bootstrap.ps1 -DryRun        # prints the az commands, runs none
pwsh scripts/azure-bootstrap.ps1                # creates <prefix>-tfstate-rg, the account, container tfstate
```

It prints the account name and the `terraform init` flags. Keep the account name: both roots use it.
It creates, in resource group `chargeflow-tfstate-rg`: a StorageV2 account with HTTPS only, TLS 1.2,
no public blob access, shared-key access off, versioning and 30 days of soft delete, the container
`tfstate`, and your `Storage Blob Data Contributor` assignment (the container creation is retried while
that propagates).

## 2. Foundation and data services (`deploy/terraform`)

```powershell
terraform -chdir=deploy/terraform init `
  '-backend-config=storage_account_name=<account>' '-backend-config=container_name=tfstate' `
  '-backend-config=key=chargeflow.tfstate' '-backend-config=use_azuread_auth=true' `
  '-backend-config=tenant_id=<tenant-id>'
terraform -chdir=deploy/terraform plan -out tfplan
terraform -chdir=deploy/terraform apply tfplan
```

Recommended in `terraform.tfvars`: `aks_authorized_ip_ranges = ["<your public IP>/32"]` (otherwise
the API server is open to the internet, authentication still required; `scripts/azure-deploy.ps1` sets your
current address by default when the file leaves it unset). For a throwaway environment
also `key_vault_purge_protection_enabled = false` (see [Teardown](#teardown); it cannot be turned off
later).

What to expect: several dozen resources in `chargeflow-rg` (network, private DNS zones, AKS, ACR, two Key
Vaults, three identities, Postgres, Managed Redis, Event Hubs with six event hubs, two private endpoints,
the Terraform-written Key Vault secrets). **Durations are unknown** (never run); the azurerm provider allows up to about 45
minutes for Managed Redis alone, and AKS and Postgres take several minutes each. A run of 30 to 60
minutes would not be surprising.

Known first-apply failures and what to do:

| Error | Cause | Action |
|---|---|---|
| `403` / `Forbidden` writing `db-password`, `db-password-<role>`, `redis-key` or `kafka-jaas` | Your `Key Vault Secrets Officer` assignment on that vault had not propagated within the built-in 120 s wait (`time_sleep.key_vault_rbac`, `time_sleep.db_admin_key_vault_rbac`) | wait a few minutes, `terraform apply` again; nothing to repair |
| `LinkedAuthorizationFailed` on the AKS cluster | the control-plane identity's `Network Contributor` on the subnet had not propagated | wait a minute, `terraform apply` again |
| `QuotaExceeded` / `OperationNotAllowed` mentioning cores | DSv5 quota | raise the quota (portal, Quotas) or choose `node_vm_size`/`location` |
| SKU not available for Managed Redis | region | another region or `redis_sku_name` |
| `MissingSubscriptionRegistration` | a resource provider is not registered | `az provider register --namespace <Microsoft.X>` then apply again |

Then:

```powershell
terraform -chdir=deploy/terraform output
az aks get-credentials -g (terraform -chdir=deploy/terraform output -raw resource_group) `
  -n (terraform -chdir=deploy/terraform output -raw aks_name)
kubectl get nodes
```

## 3. GitHub repository variables

Settings > Secrets and variables > Actions > **Variables** (not secrets: none is a credential). The
names are exactly the ones `.github/workflows/images.yml` reads:

| Variable | Terraform output (`deploy/terraform`) |
|---|---|
| `AZURE_CLIENT_ID` | `github_oidc_client_id` |
| `AZURE_TENANT_ID` | `tenant_id` |
| `AZURE_SUBSCRIPTION_ID` | `subscription_id` |
| `ACR_LOGIN_SERVER` | `acr_login_server` |

```powershell
terraform -chdir=deploy/terraform output -raw github_oidc_client_id
gh variable set AZURE_CLIENT_ID --body (terraform -chdir=deploy/terraform output -raw github_oidc_client_id)
gh variable set AZURE_TENANT_ID --body (terraform -chdir=deploy/terraform output -raw tenant_id)
gh variable set AZURE_SUBSCRIPTION_ID --body (terraform -chdir=deploy/terraform output -raw subscription_id)
gh variable set ACR_LOGIN_SERVER --body (terraform -chdir=deploy/terraform output -raw acr_login_server)
```

Setting them does not deploy anything yet; the next push to `main` does (step 7). Until
`AZURE_CLIENT_ID` is set the ACR steps and the `promote` job are skipped.

## 4. The operator secrets (before the addons apply)

The chart mounts six Key Vault secrets (seven with the in-cluster simulator, which `values-azure.yaml` turns
on); Terraform wrote three. The three token hashes, and the simulator seed, are yours to create (they never
pass through Terraform, so they are not in any state). **Until all of them exist every ChargeFlow pod hangs in
`ContainerCreating` (`FailedMount`)**, so create them now.

- `api-token-sha256`: the operator token (roles `admin,read`) for `/api/**` (api-dashboard) and
  `/admin/**` (session-service), sent as `Authorization: Bearer <token>`.
- `ocpi-token-sha256`: the OCPI partner token (role `read`) for `/ocpi/**`, sent as
  `Authorization: Token <base64 of the token>`.
- `demo-token-sha256`: the read-only demo token (role `read`) for the dashboard in the browser
  ([ADR 0018](adr/0018-azure-dashboard-access.md)). Only api-dashboard knows it; `/admin` and `/ocpi`
  answer it with 401. It is the token you type into the page while other people watch, so it must not
  be the operator token. It is still a long random token: generate it like the others.
- `simulator-seed` ([ADR 0019](adr/0019-in-cluster-simulator.md)): not a token hash but the seed itself
  (random 48 bytes, base64). The in-cluster simulator and session-service both derive the station secrets of
  `CF-001`..`CF-003` from it, so it is a root secret for the demo stations only (nobody can use it for
  `/admin`, `/api` or `/ocpi`; the operator token never enters the cluster). Like the role passwords and
  the others it is a file in the CSI mount of the other six pods and a key of the synced Secret; the simulator
  pod itself has no mount, no workload identity and no vault access, only the one environment variable
  `STATION_PASSWORD_SEED` (a `secretKeyRef` to that Secret). Needed only while
  `simulator.enabled` is true (the Azure values default); with `simulator.enabled=false` the chart does not list
  it and you can skip it. **It must exist before the first sync** because the chart lists it.

Generate each token in the shell without echoing it (the history records the commands, not the
values), put it in your password manager, and store only its SHA-256 hex in the vault:

```powershell
$kv = terraform -chdir=deploy/terraform output -raw key_vault_name

function New-ChargeFlowToken {
    $bytes = [byte[]]::new(32)
    [Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
    [Convert]::ToBase64String($bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_')   # 43 chars, base64url
}
function Get-Sha256Hex([string] $Text) {      # works in Windows PowerShell 5.1 and in pwsh 7
    $sha = [Security.Cryptography.SHA256]::Create()
    (($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($Text)) | ForEach-Object { $_.ToString('x2') }) -join '')
}

function Read-Secret([string] $Prompt) {      # typed or pasted, never echoed
    [System.Net.NetworkCredential]::new('', (Read-Host -AsSecureString $Prompt)).Password
}

# Preferred: let the password manager generate each token (43+ characters of letters, digits, '-' and
# '_'; no spaces) and paste it into the hidden prompt. Nothing passes through the clipboard of this shell.
$apiToken = Read-Secret 'operator token (from the password manager)'
az keyvault secret set --vault-name $kv --name api-token-sha256 --value (Get-Sha256Hex $apiToken) --output none

$ocpiToken = Read-Secret 'OCPI partner token (from the password manager)'
az keyvault secret set --vault-name $kv --name ocpi-token-sha256 --value (Get-Sha256Hex $ocpiToken) --output none

$demoToken = Read-Secret 'demo token, read-only (from the password manager)'
az keyvault secret set --vault-name $kv --name demo-token-sha256 --value (Get-Sha256Hex $demoToken) --output none

# The simulator seed: random 48 bytes, base64 (64 characters; the code needs at least 32). It is generated in
# memory and sent to the Key Vault data plane from this process (REST), so it is on no command line and in no
# file, the terminal or the repo. (`az keyvault secret set --value` would put it on the command line.)
$seedBytes = [byte[]]::new(48)
[Security.Cryptography.RandomNumberGenerator]::Fill($seedBytes)
$simulatorSeed = [Convert]::ToBase64String($seedBytes)
$kvAccess = az account get-access-token --resource https://vault.azure.net --query accessToken -o tsv
Invoke-RestMethod -Method Put -Uri "https://$kv.vault.azure.net/secrets/simulator-seed?api-version=7.4" `
  -Headers @{ Authorization = "Bearer $kvAccess" } -ContentType 'application/json' `
  -Body (@{ value = $simulatorSeed } | ConvertTo-Json) | Out-Null
Remove-Variable kvAccess, simulatorSeed, seedBytes

az keyvault secret list --vault-name $kv --query '[].name' -o tsv   # seven names with the simulator, else six
```

(The seed goes to Key Vault in the request body of the REST call above and is never printed. The signed-in
identity needs set permission on secrets, as for the hashes. Rotating it later: send a new value the same
way, wait until the synced Secret has changed (the CSI driver refreshes it within about 2 minutes; compare
`kubectl -n chargeflow get secret chargeflow-backends -o jsonpath='{.metadata.resourceVersion}'` before
and after, which prints no secret value), and only then run `kubectl -n chargeflow rollout restart
deployment session-service station-simulator`; restarting earlier makes both pods read the old seed again.
session-service rewrites the hashes at startup.)

Alternative: `$apiToken = New-ChargeFlowToken` (256 bits from the OS random generator) and hand it to the
password manager with `Set-Clipboard -Value $apiToken`. Be aware that on Windows with clipboard history
(Win+V) or clipboard sync turned on, the token stays in that history (and may be synced) until you delete
the entry there; overwriting the clipboard does not remove it. Prefer the prompt above if that is on.

Only hashes appear on a command line, never the seed; a SHA-256 of a 256-bit random token reveals nothing.
Keep `$apiToken`, `$ocpiToken` and `$demoToken` (the seed is not needed again) in this session for steps 8 to 11, or read them again
later with `Read-Secret`.

Rotation (later): set a new hash, then `kubectl -n chargeflow rollout restart deployment` (environment
variables are read at container start; the CSI driver refreshes the synced Secret every 2 minutes).

## 5. Check the ingress controller before the addons apply

The addons root imports the web application routing add-on's `NginxIngressController` `default` and
server-side applies `ingressClassName`, `controllerNamePrefix: nginx` and the DNS-label annotation
**with `force_conflicts`**. If the add-on's real object has a different `controllerNamePrefix`, that apply
would overwrite it. Look first:

```powershell
kubectl get nginxingresscontroller
kubectl get nginxingresscontroller default -o yaml
```

Expected: `spec.ingressClassName: webapprouting.kubernetes.azure.com` and
`spec.controllerNamePrefix: nginx`. If either differs, edit `kubernetes_manifest.default_ingress_controller`
in `deploy/terraform/addons/main.tf` to the observed values before applying. If the object does not
exist yet, wait a minute after the foundation apply (the add-on creates it) and look again.

Note: Microsoft announced that the add-on's NGINX gets security patches only through November 2026
and recommends the Gateway API (ADR 0016, Consequences). Record in the results what the portal or
`az aks show` says about the add-on at the time of the apply.

## 6. Argo CD (`deploy/terraform/addons`)

```powershell
terraform -chdir=deploy/terraform/addons init `
  '-backend-config=storage_account_name=<account>' '-backend-config=container_name=tfstate' `
  '-backend-config=key=chargeflow-addons.tfstate' '-backend-config=use_azuread_auth=true' `
  '-backend-config=tenant_id=<tenant-id>'
$env:TF_VAR_acme_email = '<your email>'        # personal: never commit it
terraform -chdir=deploy/terraform/addons plan -var 'state_storage_account_name=<account>' -out tfplan
terraform -chdir=deploy/terraform/addons apply tfplan
terraform -chdir=deploy/terraform/addons output -raw ingress_host     # <dns_label>.westeurope.cloudapp.azure.com
```

For a demo, set `acme_server = "production"` before this apply (`deploy/terraform/addons/demo.tfvars.example`
copied to `deploy/terraform/addons/terraform.tfvars`, or add `-var 'acme_server=production'` to the plan),
so the first certificate is already trusted. Without it `acme_server` is `staging` (the variable default);
staging is also the fallback when production issuance fails (step 9). Do not leave a placeholder for
`acme_email` in `terraform.tfvars`: a value there takes precedence over `TF_VAR_acme_email`. The apply installs Argo CD
3.6.3 (chart 10.20.2) and the root Application, and sets the DNS label on the ingress IP. Argo CD then syncs, in waves:
cert-manager v1.21.3 (-2), the ClusterIssuer `letsencrypt` (-1), and the chart `chargeflow` (0).

Argo CD UI (not public):

```powershell
kubectl -n argocd port-forward svc/argocd-server 8080:443      # then https://localhost:8080, user admin
kubectl -n argocd get secret argocd-initial-admin-secret -o jsonpath='{.data.password}'   # base64; decode it
```

Change the password after the first login (`argocd account update-password`) and delete that Secret.

```powershell
kubectl -n argocd get applications          # chargeflow-root, cert-manager, cluster-issuer, chargeflow
kubectl -n chargeflow get pods
```

**Expected at this point: `ImagePullBackOff`** on every ChargeFlow pod. `deploy/azure/image-tag.yaml`
still holds the placeholder tag `bootstrap`, which is not an image in ACR. It clears with step 7.
If instead the pods sit in `ContainerCreating`, see [Diagnostics](#diagnostics) (operator secrets or
workload identity).

## 7. First images and promotion

Push any commit to `main` (or re-run the latest `Images and cluster` workflow on `main` after the
variables exist). `images.yml` then, per service: builds, scans with Trivy, pushes to GHCR, logs in to
Azure with OIDC, pushes `<acr>/chargeflow-<module>:<sha>`; then the `promote` job commits
`chore(deploy): promote <sha7> [skip ci]` that rewrites `deploy/azure/image-tag.yaml`. Argo CD polls
`main` (about every 3 minutes) and rolls the Deployments to that tag.

Check:

```powershell
az acr repository list -n (terraform -chdir=deploy/terraform output -raw acr_name) -o table
git pull; Get-Content deploy/azure/image-tag.yaml
kubectl -n chargeflow get pods -w
```

**Branch protection** (ADR 0016): the promote job pushes straight to `main` with `GITHUB_TOKEN`. If
`main` requires pull requests or status checks that push is rejected and the job fails after three
attempts. Decide before this step: no PR requirement on `main`, or a ruleset bypass for a dedicated
GitHub App whose token the job uses (a code change to `images.yml`).

A Trivy finding fails the `images` job and then nothing is promoted: fix or document it in
`.trivyignore` first.

## 8. A station credential, and a card

```powershell
$h = terraform -chdir=deploy/terraform/addons output -raw ingress_host
$auth = @{ Authorization = "Bearer $apiToken" }
# While the certificate is still the Let's Encrypt staging one, add -SkipCertificateCheck to every
# Invoke-RestMethod below (and -k to curl).

# Smoke-test station secret, returned exactly once (a second PUT rotates it). Keep it in a variable, not on
# screen. CF-004 is the smoke station: the in-cluster simulator owns CF-001..CF-003 (derived secrets), and a
# PUT for one of those would break that simulator station until session-service restarts.
$stationSecret = (Invoke-RestMethod -Method Put -Uri "https://$h/admin/stations/CF-004/credential" -Headers $auth).secret
# Hand it to the password manager / the station. Set-Clipboard works, but see step 4 on Windows
# clipboard history; the smoke test below can use $stationSecret from this session directly.

# Cards: the dev seed already has CARD-001..CARD-003 (ACCEPTED; used by the simulator), CARD-004 (ACCEPTED, smoke
# test only) and CARD-BAD (BLOCKED).
Invoke-RestMethod -Uri "https://$h/admin/cards" -Headers $auth | Format-Table idTag, status, monthlyLimit, currency

# A fleet with a monthly limit, and a card in it
$fleet = Invoke-RestMethod -Method Post -Uri "https://$h/admin/fleets" -Headers $auth -ContentType 'application/json' `
  -Body '{"name":"Demo Fleet","monthlyLimit":500.00,"currency":"EUR"}'
Invoke-RestMethod -Method Put -Uri "https://$h/admin/cards/CARD-002" -Headers $auth -ContentType 'application/json' `
  -Body (@{ status = 'ACCEPTED'; ownerName = 'Demo Driver'; fleetId = $fleet.id } | ConvertTo-Json)
```

Use a station id the gateway accepts (`CF-` and three or more digits). For the smoke test use
`CF-004` with `CARD-004`: it has a location row from the dev seed (`ocpi.station_location`), so its CDRs also
appear in OCPI, and the in-cluster simulator does not use it. A station without a location row is never
published through OCPI.

The laptop demo traffic script (step 11) registers a new secret for each of its stations `CF-001`..`CF-00N`.
That does not touch `CF-004` unless you pass `-Stations 4` or more, but it does break the in-cluster
simulator (see step 11). To run the smoke test again later, issue a new `CF-004` secret with the PUT above.

## 9. Let's Encrypt: production for demos, staging as the fallback

With `acme_server = "production"` from step 6 (the demo configuration) the first certificate is trusted:

```powershell
kubectl -n chargeflow get certificate                        # chargeflow-tls READY True
kubectl get challenges -A                                    # empty once issued
curl.exe -sI "https://$h/api/stations"                       # without -k: trusted, HTTP 401
```

If the certificate does not become ready, `kubectl -n chargeflow describe certificate chargeflow-tls` and
`kubectl -n chargeflow describe order` show why. A Let's Encrypt rate limit (the error says `rateLimited`
or "too many certificates") cannot be waited out during a demo, so fall back to staging.

After a failed issuance cert-manager records the failure on the Certificate and waits before it tries
again (the backoff starts at about an hour). The issuer keeps its name `letsencrypt`, so switching it to
staging does not end that wait, and deleting the Secret does not either (after a failed first issuance
the Secret may not even exist). Delete the Certificate instead: cert-manager's ingress-shim recreates it
from the `cert-manager.io/cluster-issuer` annotation and `tls.secretName` of the Ingress `chargeflow`
(both from the chart: `ingress.clusterIssuer`, `ingress.tlsSecret`), and the new Certificate starts
without the backoff. **This fallback has not been run on Azure.**

```powershell
terraform -chdir=deploy/terraform/addons apply -var 'state_storage_account_name=<account>' -var 'acme_server=staging'

# 1. wait until the issuer points at staging (repeat until it does)
kubectl get clusterissuer letsencrypt -o jsonpath='{.spec.acme.server}'
#    expected: https://acme-staging-v02.api.letsencrypt.org/directory
kubectl -n argocd get application cluster-issuer -o jsonpath='{.status.sync.status} {.status.health.status}'
#    expected: Synced Healthy

# 2. only then start a fresh issuance
kubectl -n chargeflow delete certificate chargeflow-tls      # ingress-shim recreates it within seconds
kubectl -n chargeflow delete secret chargeflow-tls --ignore-not-found   # only matters if a certificate was issued
kubectl -n chargeflow get certificate chargeflow-tls -w      # recreated, READY False -> True
Get-ServedIssuer $h                                          # CN=(STAGING) ... (function below)
```

If `kubectl -n chargeflow get certificate` does not list `chargeflow-tls` again after a minute, check the
cert-manager log (`kubectl -n cert-manager logs deploy/cert-manager`). Alternative with the cert-manager
CLI `cmctl` (not installed by anything in this repository): `cmctl renew -n chargeflow chargeflow-tls`
starts a new issuance of the existing Certificate. With staging the browser shows a certificate warning,
every command below needs `-SkipCertificateCheck` (`-k` for curl), and the demo traffic of step 11 does
not connect. Unverified: whether `*.cloudapp.azure.com` host names run into Let's Encrypt's per-domain
limits across repeated deployments (the host name changes with every deployment); record what you see.

With `acme_server = "staging"` (the default without the demo configuration):

```powershell
kubectl -n chargeflow get certificate                        # chargeflow-tls READY True (staging)
kubectl get challenges -A                                    # empty once issued
curl.exe -skI "https://$h/api/stations"                       # 401: the path works, the cert is untrusted
```

What a staging certificate looks like: browsers refuse it (`NET::ERR_CERT_AUTHORITY_INVALID` or
similar), `curl.exe -sI` without `-k` fails with `SSL certificate problem: unable to get local issuer
certificate`, and its issuer name starts with `(STAGING)`. To see the issuer of the certificate that is
actually served (the certificate is public, nothing secret is printed):

```powershell
function Get-ServedIssuer([string] $HostName) {
    $tcp = [Net.Sockets.TcpClient]::new($HostName, 443)
    $ssl = [Net.Security.SslStream]::new($tcp.GetStream(), $false, { $true })
    try { $ssl.AuthenticateAsClient($HostName); $ssl.RemoteCertificate.Issuer } finally { $ssl.Dispose(); $tcp.Dispose() }
}
Get-ServedIssuer $h        # staging: CN=(STAGING) ...; production: an issuer without (STAGING)
```

Record the time from the addons apply to `READY True` (results section). When staging issued a
certificate, switch in this order. The apply only changes the root Application's values; the ClusterIssuer
changes when Argo CD has synced the `cluster-issuer` Application, and a certificate requested before that
comes from staging again.

```powershell
terraform -chdir=deploy/terraform/addons apply -var 'state_storage_account_name=<account>' -var 'acme_server=production'

# 1. wait until the issuer points at production (repeat until it does; normally within a few minutes)
kubectl get clusterissuer letsencrypt -o jsonpath='{.spec.acme.server}'
#    expected: https://acme-v02.api.letsencrypt.org/directory   (staging: https://acme-staging-v02...)
kubectl -n argocd get application cluster-issuer -o jsonpath='{.status.sync.status} {.status.health.status}'
#    expected: Synced Healthy

# 2. only then make cert-manager issue again
kubectl -n chargeflow delete secret chargeflow-tls
kubectl -n chargeflow get certificate chargeflow-tls -w      # READY False -> True
Get-ServedIssuer $h                                          # no (STAGING) any more
curl.exe -sI "https://$h/api/stations"                       # without -k: trusted, HTTP 401
```

If the Secret was deleted too early and a staging certificate came back, simply repeat step 2 once the
issuer shows the production URL. Deleting the Secret works here because staging had issued a certificate.
If the production issuance then fails (`READY False`, a failure in `kubectl -n chargeflow describe
certificate chargeflow-tls`), deleting the Secret again does not retry before cert-manager's backoff ends:
delete the Certificate as in the staging fallback above (or `cmctl renew`).

If HTTP-01 never completes: `kubectl describe challenge -A` (port 80 reachable? the solver Ingress uses
class `webapprouting.kubernetes.azure.com`), and check that `nslookup $h` returns the ingress IP
(`kubectl -n app-routing-system get svc`).

## 10. Smoke test

```powershell
pwsh scripts/azure-smoke.ps1 -Host $h -StationId CF-004 -SimulatorRunning -DryRun   # what it will send, secrets masked

$env:CHARGEFLOW_STATION_SECRET = $stationSecret    # from step 8
$env:CHARGEFLOW_API_TOKEN      = $apiToken         # from step 4 (or Read-Secret)
$env:CHARGEFLOW_OCPI_TOKEN     = $ocpiToken
$env:CHARGEFLOW_DEMO_TOKEN     = $demoToken
pwsh scripts/azure-smoke.ps1 -Host $h -StationId CF-004 -SimulatorRunning
```

`-StationId CF-004` and the default card `CARD-004` keep the smoke away from the simulator's stations and cards.
`-SimulatorRunning` relaxes check 13 only (OCPI `X-Total-Count` rose by at least one, because the simulator's
CDRs count too); leave it out with the simulator off (`simulator.enabled=false`), then check 13 stays exactly +1.

(Add `-SkipCertificateCheck` while the certificate is from staging. Use the environment variables, not the
`-StationSecret`/`-ApiToken`/`-OcpiToken`/`-DemoToken` SecureString parameters, when you start the script
with `pwsh ...` from a PowerShell prompt: `pwsh` is a separate process and a SecureString cannot be
passed to it as an argument. Running the script in the same session (`& ./scripts/azure-smoke.ps1 ...`) should accept them; that was not tried.
The variables exist only in the current terminal session; close it when you are done. `CHARGEFLOW_DEMO_TOKEN`
is optional: without it check 19 prints one SKIP line.) It asserts, with one exit code each: actuator not reachable through the ingress
(15), unauthenticated `/api/stations` is 401 (16), the OCPP handshake without or with a wrong Basic
secret is 401 (17), the dashboard files `/`, `/index.html`, `/app.js` and `/style.css` are 200 without a
token and `/` is the dashboard page (18), the demo token gets 200 on `/api/stations` and 401 on
`PUT /admin/stations/CF-004/credential` (19), baselines (10), one k6 session of `CF-004` on `CARD-004`
over `wss://` (11), `/api/cdrs` `totalItems` +1 (12), OCPI `X-Total-Count` +1, or at least +1 with `-SimulatorRunning` (13), no `/api/anomalies` finding for that session (14).
The script header documents every option. **If 11 to 13 fail, Event Hubs compatibility is the first
suspect** (see the checks below and the fallback in ADR 0015).

The smoke adds one real session and CDR (and spends on `CARD-004` if it has a limit).

## 11. Show it: the dashboard with live demo traffic

Needs a trusted (production) certificate: step 9.

1. Open `https://<ingress_host>/` in a browser (`$h` from step 8). The page loads without a token and
   shows a token form.
2. Enter the **demo token** (`$demoToken`, from the password manager). The page keeps it in the tab's
   `sessionStorage` until the tab closes or you press "Sign out", and sends it as a Bearer header on
   every API call. A rejected token is cleared and the form comes back with "That token was not
   accepted". Do not type the operator token into the page while other people watch: it can call `/admin`.
3. With the in-cluster simulator on (the Azure values default) the page already has something to show: three
   stations (`CF-001`..`CF-003`) online and about one session per station every 2 minutes (measured over the
   first 17 minutes of the third apply, see [below](#in-cluster-simulator-what-is-not-verified)); check with
   `kubectl -n chargeflow get pods -l app.kubernetes.io/name=station-simulator`. Nothing else to start.

   **Alternative: the laptop script.** `scripts/azure-demo-traffic.ps1` still works (more stations, the fast
   demo scenario, runs only while you are at the keyboard). It **rotates the secrets of `CF-001`..`CF-00N`**,
   which would break the in-cluster simulator's stations, so run it only with the in-cluster simulator off
   (change `simulator.enabled` to `false` in `values-azure.yaml` on `main`; Argo CD syncs it, and a `--set` on
   a manual render would be reverted by Argo self-heal). When you are done, restore the derived hashes: restart session-service
   (`kubectl -n chargeflow rollout restart deployment session-service`; `DemoStationSeeder` rewrites them), or
   switch the simulator on again (the change adds `DEMO_STATIONS_SEED` to session-service, which rolls it, and
   the seeder rewrites the hashes at that start).


   ```powershell
   pwsh scripts/azure-demo-traffic.ps1 -Host $h -Stations 3 -DryRun     # the plan, secrets masked, runs nothing

   $env:CHARGEFLOW_API_TOKEN = $apiToken      # the operator token, as for the smoke test
   pwsh scripts/azure-demo-traffic.ps1 -Host $h -Stations 3
   ```

   (Same reason as step 10: started as `pwsh ...` the script cannot receive `-OperatorToken` as a
   SecureString argument, so it reads the environment variable.)

   It builds the station simulator image locally (`docker/service.Dockerfile`, `MODULE=station-simulator`;
   the first build runs Maven inside Docker and can take several minutes), registers a credential for
   each station `CF-001`..`CF-00N` (`-Stations` 1 to 10, default 3) through
   `PUT /admin/stations/<id>/credential` with the operator token, and starts one container per station
   (`chargeflow-demo-CF-00N`, dev profile, the fast demo scenario) against `wss://<host>/ocpp`. The
   stations show as online once their containers have connected, and sessions follow continuously. It
   runs until Ctrl+C, then removes the containers; `pwsh scripts/azure-demo-traffic.ps1 -Stop` removes
   leftovers of an interrupted run.

Things to know:

- **Each run of the laptop script rotates the secrets** of the stations it uses (`CF-001`..`CF-00N`): the
  in-cluster simulator's derived secrets stop working until session-service restarts. The smoke station
  `CF-004` is only touched with `-Stations 4` or more.
- **Staging certificate:** the script warns that the certificate is not trusted. `-SkipCertificateCheck`
  only affects the credential PUT; the simulated stations run in containers and cannot connect to a
  staging certificate.
- The operator token is used only by the script on your machine. Station secrets stay in memory and
  reach the containers through an environment variable; nothing is printed or written to a file.
- The demo token works only on api-dashboard and is read-only; the dashboard page itself is public to
  anyone with the URL, and the token is the only gate to the data ([ADR 0018](adr/0018-azure-dashboard-access.md)).
- Exit codes of the script: 2 invalid input, 4 Docker not usable, 5 image build failed, 6 credential
  registration failed, 7 container start failed (`-SelfTest` exits 3 on a failure).

## In-cluster simulator: what is and is not verified

[ADR 0019](adr/0019-in-cluster-simulator.md). Run on Azure on 2026-12-04, see
[Results of the third real apply](#results-of-the-third-real-apply-the-in-cluster-simulator). Verified there:
the Key Vault sync of `simulator-seed` (seven keys in `chargeflow-backends`), the simulator pod reaching the
gateway in the cluster and its three stations authenticating with the derived secrets, the memory fit on the
two nodes, and the pace (about one session per station every 2.1 minutes). **Not verified:**

- growth overnight and over days: Postgres (sessions and CDRs are not pruned) and Event Hubs; the pace
  implies about 2,000 sessions and CDRs a day, but no run lasted more than about 40 minutes;
- the simulator pod's recovery after a node or gateway restart beyond the first start (it retried and
  connected within seconds when the gateway was not up yet);
- the simulator's INFO log level on Azure: the DEBUG-level OCPP frame logging measured in the third apply
  (about 13 KB a minute, roughly 19 MB a day) is now overridden by `LOGGING_LEVEL_DEV_CHARGEFLOW=INFO` in
  `values-azure.yaml` (asserted by `scripts/helm-azure-check.ps1`), but that has not run on Azure yet.

## Moving the administrator password to the db-admin vault (ADR 0022)

A deployment made before [ADR 0022](adr/0022-db-admin-identity.md) has `db-password` in the main vault,
where every service pod can read it. The change moves it and rotates it. Do the steps without a pause
between 2 and 3:

1. Merge the change to `main`. Argo CD cannot render the new chart yet (the two `db.serviceRoles.keyVault`
   parameters are `required`): `kubectl -n argocd get application chargeflow` shows a ComparisonError and
   nothing changes in the cluster.
2. `pwsh scripts/azure-deploy.ps1 -Phase Foundation` (or `terraform apply` in `deploy/terraform`). The plan
   adds the db-admin identity, its federated credential, the db-admin vault and its role assignments,
   `time_sleep.db_admin_key_vault_rbac` and six secrets there. It replaces `random_password.admin` and
   `db-password` (new vault). It updates the Postgres server's `administrator_password` in place and deletes
   nothing else. The old `db-password` in the main vault is deleted (soft-deleted; nobody can read it).
   **From here until step 3 a ChargeFlow pod that starts fails its mount**: the old chart still lists
   `db-password`. Running pods are not affected.
3. `pwsh scripts/azure-deploy.ps1 -Phase Addons`: it passes the two new values to the root app. Argo CD
   then syncs: the new ServiceAccount and class, the `db-roles` Job (it now logs in with the new
   administrator password), and the services, whose class no longer lists `db-password`.
4. Check the synced Secret: `kubectl -n chargeflow get secret chargeflow-backends -o jsonpath='{.data}'` must
   not show a `db-password` key (do not print the values). If it does (the CSI driver may keep keys it
   created earlier), it holds the old, rotated-away password. Delete it and restart the services, which
   recreate it at their next mount:
   `kubectl -n chargeflow delete secret chargeflow-backends; kubectl -n chargeflow rollout restart deployment`.
5. Run the db-admin item of the [first-apply checks](#first-apply-checks) and the smoke test (step 10).

## First-apply checks

Everything here is an open question from the Terraform, chart and Argo CD work that only a real
environment answers. Run the in-cluster ones from a throwaway pod:

```powershell
kubectl -n chargeflow run net --rm -it --restart=Never --image=busybox:1.37 -- sh
#   then inside: nslookup <host>
```

For `psql` the password never leaves the cluster. Since [ADR 0022](adr/0022-db-admin-identity.md) the
administrator's password is in no Kubernetes Secret: the debug pod runs as the db-roles Job's ServiceAccount
`chargeflow-db-admin` and mounts the Job's SecretProviderClass `chargeflow-db-admin`, and the shell inside the
pod reads the file into `PGPASSWORD`. So the password is not in the command line, the shell history, the
console or the pod spec:

```powershell
$pg = terraform -chdir=deploy/terraform output -raw postgres_fqdn
$overrides = @{
  metadata = @{ labels = @{ 'azure.workload.identity/use' = 'true' } }
  spec = @{
    serviceAccountName = 'chargeflow-db-admin'
    containers = @(@{
      name = 'psql'; image = 'postgres:16'; stdin = $true; tty = $true
      command = @('sh', '-c', "export PGPASSWORD=`"`$(cat /mnt/secrets-store/db-password)`"; exec psql 'host=$pg dbname=chargeflow user=chargeflow sslmode=verify-full sslrootcert=system'")
      volumeMounts = @(@{ name = 'db-admin'; mountPath = '/mnt/secrets-store'; readOnly = $true })
    })
    volumes = @(@{ name = 'db-admin'; csi = @{ driver = 'secrets-store.csi.k8s.io'; readOnly = $true
                   volumeAttributes = @{ secretProviderClass = 'chargeflow-db-admin' } } })
  }
} | ConvertTo-Json -Depth 10 -Compress
kubectl -n chargeflow run psql --rm -it --restart=Never --image=postgres:16 --overrides=$overrides
```

(Do not read the password out of Key Vault onto your machine. The ServiceAccount is the db-admin identity's
only federated subject, so this pod is the one way besides the Job to use that identity: delete it when done,
which `--rm` does.)

- [ ] **Event Hubs Kafka compatibility** (ADR 0015, "Kafka on Event Hubs: risk and fallback"): the
  producers use `enable.idempotence: true`, the consumers manual commits and `pause()`/`resume()`
  during outages. Evidence: the smoke passes (12, 13); no `UnsupportedVersionException`,
  `ClusterAuthorizationException`, `IDEMPOTENT` or `SaslAuthenticationException` in
  `kubectl -n chargeflow logs deploy/ocpp-gateway`, `deploy/session-service`, `deploy/billing-service`,
  `deploy/anomaly-service`; each consumer logs `partitions assigned` for its group
  (`session-service`, `session-service-spend`, `billing-service`, `anomaly-service`). Optional
  pause test: stop the Postgres server for a few minutes (`az postgres flexible-server stop`/`start`),
  generate a session, and check that it is processed after the restart and nothing reached a `.dlt`
  topic. If idempotence alone fails: `SPRING_KAFKA_PRODUCER_PROPERTIES_ENABLE_IDEMPOTENCE=false`;
  otherwise the in-cluster Kafka fallback (ADR 0015).
- [ ] **Private DNS for Event Hubs**: `nslookup <eventhubs_namespace>.servicebus.windows.net` returns a
  private address of the `private-endpoints` subnet (10.40.5.x by default) through
  `privatelink.servicebus.windows.net`. If the answer goes through **`privatelink.eventhubs.azure.net`**
  (Microsoft's newer partitioned DNS) and resolves publicly, that second zone must be added to
  `modules/network` and to the private endpoint's DNS zone group (a Terraform change).
- [ ] **Private DNS for Redis and Postgres**: `nslookup <redis_host>` (via `privatelink.redis.azure.net`)
  and `nslookup <postgres_fqdn>` (via `chargeflow.private.postgres.database.azure.com`) return private
  addresses.
- [ ] **Postgres connections**: `select usename, application_name, state, count(*) from pg_stat_activity
  group by 1,2,3;` during the first sync and a later rollout. B_Standard_B1ms has 35 user connections
  (50 minus 15 reserved); the five database services cap Hikari at 3 with min idle 1, so in steady state
  the services hold between 5 and 15 connections (at most 15), and at most 30 while every Deployment
  rolls (old and new pod). `FATAL: sorry, too many clients already` or Hikari
  `Connection is not available` in a log means raising `postgres_sku_name` (B2s) and then the pool.
- [ ] **`CREATE SCHEMA`**: since ADR 0021 the `db-roles` Job creates the schemas as the server admin
  `chargeflow` in the database `chargeflow` that Terraform created through ARM (the services then log in as
  their own roles). `select pg_get_userbyid(datdba) from pg_database where
  datname='chargeflow';` and `select has_database_privilege('chargeflow','chargeflow','CREATE');` must
  allow it; then `\dn` shows `session`, `billing`, `ocpi`, `anomaly`. A first rollout that fails with
  `permission denied for database chargeflow` needs `GRANT CREATE ON DATABASE chargeflow TO chargeflow;`
  (run by the database owner); if the admin cannot get it, record it: the fix is a Terraform change
  (create the database as the admin login).
- [ ] **Managed Redis `Balanced_B0` + HA + AOF** was accepted in the region (the apply succeeded with
  those values), and the transaction-id counter: Managed Redis writes the AOF on the replica only, so a
  failover can lose the last increments of `chargeflow:transaction-id`. session-service raises the counter
  to the highest stored id plus a headroom of 100000 (`chargeflow.session.counter-seed-headroom`) every minute
  (`chargeflow.session.counter-seed-interval`), so after a loss the counter restarts 100000 above the stored
  maximum. That covers ids issued but not yet stored as long as the Kafka backlog holds fewer than the headroom
  in StartTransaction events; the residual is a bigger backlog and the up to one minute before the next seed
  after a partial rollback ([ADR 0017](adr/0017-transaction-counter-and-retention.md),
  [architecture.md, Known limits](architecture.md#known-limits)). Ids jump by the headroom after a loss. Record
  whether you accept that residual for the demo.
- [ ] **The transaction counter is seeded and the gateway serves ids.** The gateway answers StartTransaction
  with `InternalError` until session-service has started once and written `chargeflow:transaction-id`. After
  the first rollout the key exists (`EXISTS chargeflow:transaction-id` is 1 through a Redis client in the
  cluster), a station can start a transaction, and the gateway metric
  `chargeflow_gateway_transaction_id_unavailable_total` (Prometheus name of
  `chargeflow.gateway.transaction.id.unavailable`, registered at 0 when the gateway starts) stops increasing.
  The seed log line (`Transaction id counter raised above the highest stored transaction id`) appears only when
  a seed wrote the key; no such line with an existing key is fine (the key was already at or above the maximum).
  **Reading metrics on Azure:** there is no Prometheus stack. Every service exposes `health`, `info`, `metrics`
  and `prometheus` under `/actuator` on its service port, so port-forward to the service (`svc/<service>`, port
  from `values.yaml`) and read `/actuator/prometheus`, or `/actuator/metrics/<name>` for one meter (for example
  `/actuator/metrics/chargeflow.gateway.transaction.id.unavailable`).
- [ ] **The first retention run completed.** session-service, anomaly-service and billing-service run
  their retention job right after startup and then hourly (ADR 0017); each run deletes at most 500,000 rows
  (100 batches of 5,000), so an old backlog drains over several runs. In all three services both
  `chargeflow.retention.deleted` (`table="outbox"` in billing-service, `table="processed_event"` in
  session-service and anomaly-service) and `chargeflow.retention.failures` are registered at 0 when the service
  starts (read them as described above); `deleted` stays 0 until a row is 14 days (7 for the outbox) old.
  `failures` must stay 0. Also check the pod logs for the failure warnings: `processed_event retention failed`
  (session-service and anomaly-service) and `outbox retention failed` (billing-service). Any such warning (for
  example a missing privilege on the new indexes) is a finding to record.
- [ ] **Concurrency pin.** On Azure session-service runs with `SPRING_KAFKA_LISTENER_CONCURRENCY=3` and a
  Hikari pool of 3 (`values-azure.yaml`; the application default is 6 with a pool of 16 on kind). The pods'
  environment shows both. Raising either needs `postgres_sku_name` and the pool reviewed together first
  (ADR 0017); the connection check above must be repeated with the new numbers.
- [ ] **D2s_v5 quota** was enough (no quota error), including the surge node of a node image upgrade.
- [ ] **GitHub OIDC**: the `Log in to Azure (OIDC)` step of `images.yml` succeeded (else check the
  subject claim, [Prerequisites](#0-prerequisites)).
- [ ] **Branch protection vs. the promote push**: the `promote` job pushed its commit (ADR 0016).
- [ ] **NGINX add-on**: `controllerNamePrefix` was `nginx` before the addons apply (step 5); the DNS
  label shows on the ingress Service (`kubectl -n app-routing-system get svc -o yaml | Select-String dns-label`);
  note the add-on's support status (patches announced through November 2026).
- [ ] **`automountServiceAccountToken: true`** on every pod when Key Vault is on (ADR 0015): check
  whether the CSI driver and workload identity still work with it `false` (least privilege); if they do,
  that is a follow-up chart change.
- [ ] **Key Vault mount**: no `FailedMount` events (`kubectl -n chargeflow get events --field-selector reason=FailedMount`),
  and `kubectl -n chargeflow get secret chargeflow-backends -o jsonpath='{.data}'` lists ten keys, eleven with the
  simulator, and no `db-password` (do not print the values).
- [ ] **TLS**: record the time to the first certificate and whether it came from production (demo
  configuration) or staging; with production, record any rate-limit error (repeated deployments on
  `cloudapp.azure.com`).
- [ ] **Dashboard in the browser** ([ADR 0018](adr/0018-azure-dashboard-access.md)): smoke checks 18 and 19
  pass; `https://<ingress_host>/` loads without a certificate warning, shows the token form, accepts the
  demo token, and "Sign out" brings the form back; the browser's developer console shows no
  Content-Security-Policy violation.
- [ ] **Demo traffic**: `azure-demo-traffic.ps1` starts its containers, the stations show as online on
  the dashboard and sessions and CDRs appear; Ctrl+C removes the containers.
- [ ] **In-cluster simulator** (ADR 0019): `kubectl -n chargeflow get secret chargeflow-backends -o jsonpath='{.data}'`
  lists eleven keys including `simulator-seed` (do not print the values); the station-simulator pod is Running and
  its log shows three stations connected; the dashboard shows `CF-001`..`CF-003` online; the pod's memory
  (`kubectl -n chargeflow top pod`, needs metrics-server) stays below 384Mi and no node reports memory pressure;
  count CDRs after an hour and again the next day (`/api/cdrs`, `totalItems`) and compare with about 1,900 a day;
  watch the Postgres storage (portal, Metrics) for growth.
- [ ] **Postgres service roles and verified TLS** ([ADR 0021](adr/0021-postgres-service-roles.md), never applied yet):
  the Argo CD sync ran the hook `db-roles` before the services (`kubectl -n chargeflow get jobs`: `db-roles`
  Complete; `kubectl -n chargeflow logs job/db-roles` ends with `ALTER DEFAULT PRIVILEGES` and shows no
  `ERROR`); the five database services are Ready and their logs show no `password authentication failed`,
  `permission denied` or certificate error (`PKIX`, `SSLHandshakeException`); in the `psql` debug pod
  (above) `\dn` shows `session`, `billing`, `ocpi` and `anomaly` owned by `chargeflow_<schema>`, and
  `SELECT tableowner, count(*) FROM pg_tables WHERE schemaname IN ('session','billing','ocpi','anomaly') GROUP BY 1`
  lists only the four `chargeflow_*` owners; the smoke test (step 10) passes, which writes through every
  service and reads through the dashboard and OCPI.
- [ ] **db-admin identity and vault** ([ADR 0022](adr/0022-db-admin-identity.md), never applied yet):
  `az keyvault secret list --vault-name <key_vault_name> --query [].name` has no `db-password`, and the same for
  `<db_admin_key_vault_name>` lists exactly `db-password` and the five `db-password-<role>`;
  `az role assignment list --scope <db-admin vault id> -o table` shows `Key Vault Secrets User` for
  `<prefix>-db-admin` only (and your `Secrets Officer`); the `db-roles` Job completes (its pod mounted
  `chargeflow-db-admin` as ServiceAccount `chargeflow-db-admin`: `kubectl -n chargeflow get events --field-selector reason=FailedMount`
  is empty); the Secret `chargeflow-backends` has no `db-password` key; and a negative test: a pod running as
  ServiceAccount `chargeflow` that mounts `chargeflow-db-admin` (the psql overrides above with
  `serviceAccountName = 'chargeflow'`) fails its mount with a token-exchange error such as `AADSTS70021` (no matching federated identity record).
- [ ] **NetworkPolicies** ([ADR 0020](adr/0020-network-policies.md), never applied yet):
  `kubectl -n chargeflow get networkpolicy` lists `chargeflow-default-deny-ingress` and the four
  `<service>-ingress` policies; every Deployment is Ready (probes come from the node, which Cilium allows);
  `kubectl -n app-routing-system get pods` shows the NGINX controller in that namespace; the smoke test
  (step 10) passes, which exercises all four Ingress backends through NGINX; the simulator's CDRs keep
  rising (simulator -> gateway); `kubectl run np-probe -n default --rm -i --restart=Never --image=curlimages/curl -- curl -sS -m 5 http://api-dashboard.chargeflow:8084/actuator/health`
  times out (it answered before); the certificate still renews (`chargeflow-tls` Ready on a fresh apply: the
  HTTP-01 solver pods in `chargeflow` are not selected by the deny).
- [ ] **Event Hubs metrics** after the smoke: `IncomingMessages` and `OutgoingMessages` above zero,
  `ThrottledRequests`, `ServerErrors` and `UserErrors` zero (portal, Event Hubs namespace, Metrics).

## Diagnostics

| Symptom | Look at |
|---|---|
| Pod `ContainerCreating` for minutes | `kubectl -n chargeflow describe pod <pod>`: `FailedMount` from the CSI driver means a missing operator secret (step 4: `api-token-sha256`, `ocpi-token-sha256`, `demo-token-sha256` or, with the simulator on, `simulator-seed`; `az keyvault secret list` must show six names, seven with the simulator), a wrong vault name, or the workload identity (client id annotation on ServiceAccount `chargeflow`, federation subject `system:serviceaccount:chargeflow:chargeflow`, `Key Vault Secrets User`) |
| `db-roles` Job pod `ContainerCreating`, `FailedMount` on `chargeflow-db-admin` (sync stuck in wave -1) | the db-admin side (ADR 0022): `db.serviceRoles.keyVault.name`/`.clientId` from the Terraform outputs `db_admin_key_vault_name`/`db_admin_identity_client_id` (addons applied after the foundation?), the client id annotation on ServiceAccount `chargeflow-db-admin`, the federation subject `system:serviceaccount:chargeflow:chargeflow-db-admin`, `Key Vault Secrets User` of `<prefix>-db-admin` on the db-admin vault, and the six secrets in that vault |
| `CreateContainerConfigError` for a few seconds | normal on the first rollout: the Secret `chargeflow-backends` appears with the first CSI mount |
| `ImagePullBackOff` | tag `bootstrap` before the first promotion (step 7); later: the tag in `image-tag.yaml` is missing in ACR, or the kubelet lost `AcrPull` |
| `CrashLoopBackOff` | `kubectl -n chargeflow logs <pod> --previous`: database (`permission denied`, `too many clients`), Kafka (SASL, `UnsupportedVersion`), Redis (TLS, auth) |
| Pod not ready | `kubectl -n chargeflow describe pod <pod>` (probe failures); readiness includes db/redis per service |
| 502/504 from NGINX on every route, pods Ready | the NetworkPolicy source namespace (ADR 0020): `kubectl -n app-routing-system get pods` must show the controller; if the add-on moved it, set `networkPolicy.ingressControllerNamespace`. Quick test: `kubectl -n chargeflow delete networkpolicy --all` (Argo CD self-heal recreates them within minutes) |
| A new in-cluster caller times out (debug pod, another namespace) | expected: only NGINX, station-simulator and (with the ServiceMonitor) Prometheus may connect (ADR 0020); use `kubectl port-forward`, which is not subject to NetworkPolicy |
| Argo app `OutOfSync`/`Degraded` | Argo UI (port-forward, step 6) or `kubectl -n argocd get applications`; `kubectl -n argocd describe application chargeflow` shows the render error (a `required` value names its Terraform output) |
| Certificate not ready | `kubectl -n chargeflow describe certificate chargeflow-tls`, `kubectl get challenges -A`, `kubectl -n cert-manager logs deploy/cert-manager`. After a failed issuance cert-manager backs off (about an hour) before retrying; to retry now, fix the cause (or switch the issuer, step 9), then `kubectl -n chargeflow delete certificate chargeflow-tls` (ingress-shim recreates it) or `cmctl renew -n chargeflow chargeflow-tls`; deleting only the Secret does not end the backoff |
| Station rejected | gateway log (`kubectl -n chargeflow logs deploy/ocpp-gateway`): 401 = missing/wrong Basic credentials or no secret for that id; 404 = id does not match `CF-[0-9]{3,}` |
| Events not processed | consumer logs; Event Hubs namespace metrics (throttling, errors, connections) |
| `https://<host>/` is 404 (smoke check 18) | the ingress lacks the dashboard routes: `kubectl -n chargeflow get ingress chargeflow -o yaml` must list `/`, `/index.html`, `/app.js`, `/style.css` as `Exact` to api-dashboard; Argo CD may not have synced the chart version that has them |
| `https://<host>/` is 401 (smoke check 18) | api-dashboard does not have the open paths: `kubectl -n chargeflow exec deploy/api-dashboard -- printenv AUTH_OPEN_PATHS` must print `/actuator/**,/,/index.html,/app.js,/style.css` |
| The page keeps saying "That token was not accepted" | wrong token, or the vault hash does not match it: `(Get-Sha256Hex $demoToken) -eq (az keyvault secret show --vault-name $kv -n demo-token-sha256 --query value -o tsv)` must print `True` (functions from step 4); after a changed hash, `kubectl -n chargeflow rollout restart deployment api-dashboard` |
| Demo token gets 200 on `/admin/...` or 403 instead of 401 (smoke check 19) | session-service must not know the demo token: its environment must have no `AUTH_TOKENS_1_*` (`values-azure.yaml`). After a 200 the PUT has rotated the `-StationId` secret (check 11 of the same run fails as well): issue a new one as in step 8 and update the simulator or k6 secret |
| Every pod `ContainerCreating` / `FailedMount`, or the simulator pod `CreateContainerConfigError` | `simulator-seed` is missing in Key Vault while `simulator.enabled` is true (the chart lists it, step 4): create it, or set `simulator.enabled=false`. The six services mount the vault and show `FailedMount`; the simulator pod has no mount and only reports `CreateContainerConfigError` (missing key in the Secret); `kubectl -n chargeflow describe pod <pod>` names the object |
| Simulated stations offline, gateway log shows 401 on the handshake | the seed in the simulator pod and in session-service differ (the Secret `chargeflow-backends` key `simulator-seed` is the one source for both: check both pods restarted after a change), or session-service was not restarted after a rotation of the seed or after a `PUT /admin/stations/CF-00N/credential` / the laptop script overwrote the derived hash: `kubectl -n chargeflow rollout restart deployment session-service`, then the simulator |
| Postgres storage keeps growing | sessions and CDRs are not pruned and the simulator adds about 2,000 CDRs a day (pace measured over 17 minutes, growth over days not measured, ADR 0019): check table sizes through the `psql` pod in the first-apply checks; turn the simulator off (`simulator.enabled=false`) or tear the demo down; the pruned tables are only `processed_event` and the published outbox rows |
| Browser certificate warning | staging certificate (step 9: `Get-ServedIssuer $h`); switch to production |
| Demo stations do not show as online | `docker logs chargeflow-demo-CF-001` while the laptop script runs (the containers are removed when they stop): a TLS/PKIX error means an untrusted (staging) certificate; 401 in the handshake means the secret was rotated after the container started (another run, the smoke test's PUT): stop and start the script again; gateway log as in "Station rejected" |

Logs of everything at once: `kubectl -n chargeflow logs -l app.kubernetes.io/part-of=chargeflow --all-containers --tail=100`.

## Teardown

1. **Addons first.** `terraform destroy` of `deploy/terraform/addons` uninstalls the root Application
   (its child apps and the workloads stay: no finalizer on the root) and Argo CD, and **deletes the imported
   `NginxIngressController` `default`**, which belongs to the AKS add-on. The add-on is expected to
   recreate it (unverified). If you destroy only the addons and keep the cluster, take the controller out
   of Terraform's hands first so destroy leaves it alone:

   ```powershell
   terraform -chdir=deploy/terraform/addons state rm kubernetes_manifest.default_ingress_controller
   ```

   (or replace the resource with a `removed { from = kubernetes_manifest.default_ingress_controller
   lifecycle { destroy = false } }` block and apply). When the whole cluster goes anyway, skip that.

   ```powershell
   terraform -chdir=deploy/terraform/addons destroy -var 'state_storage_account_name=<account>'
   ```

2. **Foundation and data.** `terraform -chdir=deploy/terraform destroy`. This deletes the cluster, the
   databases with their backups (take a `pg_dump` from a pod first if the data matters), Redis, Event
   Hubs, ACR with all images, and the vault.
   **If the AKS delete runs for far longer than the create (the first real teardown ran 37 minutes) and
   then fails with `ResourceGroupDeletionBlocked`/`OperationNotAllowed`**, Azure was holding a
   platform-initiated *VM Agent Rolling Upgrade* on the node scale set (it started about 15 minutes after
   the cluster came up) and refuses to delete the scale set during one. The cluster is left in
   provisioning state `Failed` with its VMs still billing. Cancel the upgrade and delete again; the
   waiting `terraform destroy` then continues on its own:

   ```powershell
   $mc = az aks show -g chargeflow-rg -n chargeflow-aks --query nodeResourceGroup -o tsv
   $vmss = az vmss list -g $mc --query '[0].name' -o tsv
   az vmss rolling-upgrade cancel -g $mc -n $vmss
   az aks delete -g chargeflow-rg -n chargeflow-aks --yes --no-wait
   ```

   Do not walk away from a destroy that exceeds about 15 minutes: check `az aks show ... --query provisioningState`.
3. **Key Vault soft delete.** With `key_vault_purge_protection_enabled = true` (default) the vault stays
   soft-deleted for 7 days and cannot be purged early; its name stays taken. The next apply gets a new
   random suffix anyway. `az keyvault list-deleted -o table` shows it.
4. **State storage.** Not part of either root. When you are done for good:
   `az group delete -n chargeflow-tfstate-rg` (this deletes both state files).
5. GitHub: delete the four repository variables, otherwise every push to `main` tries to log in to an
   identity that no longer exists (the ACR steps fail; this turned the `Images and cluster` run on `main`
   red after the second teardown):

   ```powershell
   'AZURE_CLIENT_ID', 'AZURE_TENANT_ID', 'AZURE_SUBSCRIPTION_ID', 'ACR_LOGIN_SERVER' | ForEach-Object { gh variable delete $_ }
   ```

   Step 3 sets them again on the next deployment.

## Cost

No prices here: they change and depend on region and agreement. Put the resources into the
[Azure pricing calculator](https://azure.microsoft.com/pricing/calculator/). The running cost of an
idle demo is driven by (Terraform variables in brackets):

| Lever | Default | Notes |
|---|---|---|
| AKS nodes (`node_vm_size`, `node_count`) | 2 x `Standard_D2s_v5` | control plane is the Free tier |
| Postgres compute (`postgres_sku_name`) and storage (`postgres_storage_mb`, `postgres_backup_retention_days`) | `B_Standard_B1ms`, 32 GiB, 7 days | storage auto-grows and never shrinks |
| Managed Redis (`redis_sku_name`, `redis_high_availability_enabled`, `redis_persistence`) | `Balanced_B0`, HA on, AOF | HA off turns replication off but also requires `redis_persistence = "none"` (no persistence); changing it recreates the instance; compare both in the calculator |
| Event Hubs (`eventhubs_capacity`) | 1 throughput unit, Standard | retention up to 7 days is included |
| ACR | Basic | storage grows with every promoted image |
| Smaller items | | public IPs and the load balancer, private endpoints, Key Vault operations, the state storage account, outbound data |

Stopping the cost means `terraform destroy` (above); scaling the node pool to zero is not possible for a
system pool.

## Results of the first real apply

To be filled in by the person who runs it. Leave nothing invented here: what is not known stays empty.

| Field | Value |
|---|---|
| Date | 2026-12-02 (an Azure for Students subscription, about 100 USD of credit) |
| Region | `polandcentral`, chosen because the subscription's "Allowed resource deployment regions" policy permits only polandcentral, germanywestcentral, switzerlandnorth, norwayeast and francecentral. `westeurope` would have been rejected |
| Terraform / az CLI versions | Terraform 1.17.2, az CLI 2.89.0, Kubernetes 1.36 (AKS default of the region), AKS Free tier |
| Foundation + data apply: duration, re-runs needed (KV 403, LinkedAuthorizationFailed, other) | 50 resources in about 10 minutes of apply time, one run, no re-runs and no errors. Slowest: Managed Redis 7m19s, AKS 4m32s, Postgres 4m10s, Key Vault 2m35s (plus the 2m RBAC `time_sleep`) |
| Addons apply: duration, `NginxIngressController default` as found (prefix, class) | 1 import, 2 added, 1 changed: Argo CD 1m04s, root app 2s. Found `controllerNamePrefix: nginx`, `ingressClassName: webapprouting.kubernetes.azure.com`; the in-place update only added the DNS-label annotation. The add-on reports `defaultIngressControllerType: AnnotationControlled` |
| Time from addons apply to a staging certificate | The root app was created 16:40:32Z and `chargeflow-tls` was `READY True` at 16:41:29Z: under a minute |
| Time from switching to production to a trusted certificate | Not measured: the run stayed on the staging issuer (the smoke test used `-SkipCertificateCheck`) |
| Event Hubs compatibility verdict (idempotent producer, consumer groups, pause/resume) | Works for the full pipeline: gateway, session-service and billing-service opened transactional producers (ProducerId assigned) and the consumer groups of session-service, billing-service and anomaly-service got their partitions; one session produced a CDR end to end (smoke checks 11 to 14). Pause/resume and long-run behaviour were not exercised |
| Private DNS: Event Hubs zone used (`servicebus.windows.net` or `eventhubs.azure.net`), Redis, Postgres | `privatelink.servicebus.windows.net`, `privatelink.redis.azure.net`, `chargeflow.private.postgres.database.azure.com` (the three resolve and carry traffic: all six services were Ready) |
| Postgres connections: steady / during a full rollout | Not measured |
| Flyway `CREATE SCHEMA` worked without a GRANT (yes/no) | Yes: every service that owns a schema started and became Ready |
| Managed Redis `Balanced_B0` + HA + AOF accepted in the region (yes/no) | Yes, in `polandcentral` |
| GitHub OIDC login and promote push worked (yes/no; branch protection setting) | Yes, on the first push after the variables were set (run 46928433618, about 6 minutes, 7 images in ACR); `main` had no protection or ruleset. The repository uses GitHub's immutable subject format, so `github_oidc_subject` was set (section 0, OIDC subject) |
| `azure-smoke.ps1` exit code and output summary | PASS, all 11 checks: actuator 404 (x2), unauthenticated `/api/stations` 401, WebSocket without or with a wrong secret 401, k6 session on `CF-001`/`CARD-001` (11 of 11 k6 checks, p95 RTT 1.01 s), `/api/cdrs` 0 to 1, OCPI `X-Total-Count` 0 to 1, no anomaly for the session |
| What needed a fix (with commit) | `7a0742b`: the `github_oidc_subject` variable (immutable subject format). Not code fixes: the student subscription forced `location = polandcentral` and `node_vm_size = Standard_B2s_v2` (see below); the runbook's `Get-Sha256Hex` needed PowerShell 7 and was made portable |
| Anything else that differed from this runbook | The student subscription has 0 vCPU quota for every DSv5 family and the older D and B families are restricted for it in all five allowed regions (`NotAvailableForSubscription`), so `Standard_D2s_v5` could not be used. The only unrestricted family with quota was `Bsv2` (limit 10, regional cap 6 vCPUs): two `Standard_B2s_v2` nodes (2 vCPU, 8 GiB, burstable) ran the whole stack, with room for one surge node. `terraform.tfvars` for this run: `location`, `node_vm_size`, `github_oidc_subject`. The `~/.kube/config` on the operator's machine was malformed (`az aks get-credentials` refused to merge), so a separate `--file` kubeconfig was used. The Let's Encrypt production switch was not part of this run. **The dashboard UI cannot be opened on this deployment**: the ingress routes only `/api`, `/ocpi`, `/admin` and `/ocpp` (so `/` is a 404), and api-dashboard requires the bearer token for every path including its static files (401 through a port-forward too), which a browser cannot send on a page load. The data is reachable through `/api` with the token. **Teardown:** the addons destroy took 13 s; the foundation destroy hit the rolling-upgrade block described under Teardown (AKS delete 37+ minutes, then `Failed`, until `az vmss rolling-upgrade cancel` and `az aks delete`), after which the remaining 50 resources were destroyed and the subscription held only the state storage account and the soft-deleted Key Vault |

Since this run, the dashboard is routed and has a token form and a read-only demo token
([ADR 0018](adr/0018-azure-dashboard-access.md), steps 4, 9 and 11). The second real apply, below, ran it.

## Results of the second real apply (the demo dashboard)

Date 2026-12-02, same subscription, region and tfvars as the first apply, plus
`key_vault_purge_protection_enabled = false`; `acme_server = "production"` from the start. Deployed from `main`
at the commit that contains ADR 0018 (`eb58501`).

| Field | Value |
|---|---|
| Foundation + data apply | 50 resources, one run, no re-runs and no errors, about 10 minutes (slowest: Managed Redis 7m43s, Postgres 5m11s, AKS 5m01s, Key Vault 2m38s plus the 2m RBAC wait) |
| Six Key Vault secrets before the addons apply | Created from the operator's own terminal with hidden prompts; `az keyvault secret list` showed the six names |
| Addons apply | 1 import, 2 added, 1 changed, same as the first run; ingress host `chargeflow-fg8am3.polandcentral.cloudapp.azure.com`; `NginxIngressController default` was `nginx` / `webapprouting.kubernetes.azure.com` as before |
| Images and promotion | The `Images and cluster` workflow was re-run on `main` once the four variables existed; it succeeded and promoted the image tag to `eb58501`; all six services were Running on that tag |
| Production Let's Encrypt certificate | `chargeflow-tls` was `READY True` at the first check, about 6 minutes after the addons apply (not timed more finely); `curl` verified it without `-k`; the browser showed no warning. Issued from `https://acme-v02.api.letsencrypt.org/directory` on the first try, so the staging fallback of step 9 was not needed (and so not exercised) |
| Ingress routes | `/`, `/index.html`, `/app.js` and `/style.css` returned 200 without a token with the CSP, `nosniff` and `no-referrer` headers; `/api/stations` 401; `/actuator/health` and `/actuator/prometheus` 404 |
| `azure-smoke.ps1` | PASS, all 17 checks, including the new check 18 (four dashboard files, no token) and check 19 (demo token: 200 on `/api/stations`, 401 on the admin PUT); k6 session on `CF-001`, `/api/cdrs` 0 to 1, OCPI `X-Total-Count` 0 to 1, no anomaly |
| Browser dashboard with the demo token | Token form shown, the demo token accepted, the dashboard showed live data with no errors in the browser (operator's own browser; the built-in browser confirmed the form and the hidden "API docs" link before sign-in) |
| `azure-demo-traffic.ps1 -Stations 3` | Built the simulator image locally, registered `CF-001`..`CF-003`, started three containers; the page showed 3 of 3 stations online, sessions starting and completing on `CARD-001`, `CARD-002` and `CARD-003` (one card per station), CDRs with amounts, revenue and energy counters rising |
| Teardown | Addons destroy: 3 resources. Foundation destroy: 50 resources in one run with no errors and no rolling-upgrade block (AKS 5m46s, Managed Redis 2m56s); afterwards only the state storage account and the soft-deleted Key Vault remained. The rolling-upgrade block of the first teardown did not recur, so it is intermittent |
| What differed from the runbook | Steps 10 and 11 passed SecureString parameters to a `pwsh ...` child process, which PowerShell cannot do ("Cannot convert the value of type System.String to type System.SecureString"); both steps now use the `CHARGEFLOW_*` environment variables |
| Not exercised | The staging fallback of step 9 (production issued first time); Let's Encrypt rate limits across many repeated deployments (host names change on every deployment, so one successful issuance proves nothing about the limit); sign-out and the wrong-token message were not re-checked on Azure |

## Results of the third real apply (the in-cluster simulator)

Date 2026-12-04, same subscription, region and tfvars as the second apply (production Let's Encrypt from the
start). Deployed from `main` at `89c4ef1` (the merge of the in-cluster simulator, [ADR 0019](adr/0019-in-cluster-simulator.md)).

| Field | Value |
|---|---|
| Foundation + data apply | 50 resources, one run, no errors |
| Seven Key Vault secrets before the addons apply | Three token hashes with hidden prompts, and `simulator-seed` generated in memory and sent to the vault by REST (step 4); `az keyvault secret list` showed the seven names |
| Images and promotion | The first `Images and cluster` run on the merge commit had failed at the Azure login (`AADSTS700016`): the four GitHub variables still named the app registration destroyed by the second teardown. After step 3 reset them, re-running the same run succeeded and promoted the tag; Teardown step 5 now spells out the `gh variable delete` command |
| Rollout | All seven pods Running with 0 restarts. During the rollout one `session-service` pod waited about 90 seconds on `FailedScheduling: Insufficient cpu` (old and new pods overlap on the two small nodes) and then scheduled |
| Seed sync | `chargeflow-backends` held seven keys, including `simulator-seed` (checked by key names only, no values printed) |
| Simulator and gateway | The pod connected over `ws://ocpp-gateway:8080/ocpp`; the first attempts (about 2 seconds of `cannot reach the gateway` warnings while the gateway was still starting) were retried automatically; the three stations were `Accepted` and ran sessions with the derived secrets, one card per station |
| Memory and CPU | Simulator pod about 135 to 143 MiB (request 256 MiB, limit 384 MiB) and about 100m CPU while sessions ran; nodes at 61% and 31% memory; `session-service` peaked at about 724m CPU while starting |
| Pace | 25 sessions finished across the three stations in about 17 minutes (one per station every 2.1 minutes, about 2,000 sessions and CDRs a day) |
| Log volume | The simulator logs every OCPP frame at DEBUG: about 13 KB a minute, roughly 19 MB a day |
| Dashboard | With no laptop involved the page showed 4 of 4 stations online (`CF-001`..`CF-003` from the simulator, `CF-004` the smoke station), active and completed sessions, CDRs with amounts, revenue and energy counters rising |
| `azure-smoke.ps1 -StationId CF-004 -SimulatorRunning` | PASS, all 17 checks, including check 13 (`X-Total-Count` 24 to 25: the simulator's CDRs also count). A first run stopped at check 11 only because Docker Desktop was not running (k6 runs in a container); it was not a deployment fault, and the rerun passed |
| Production certificate | `chargeflow-tls` `READY True` about 7 minutes after the addons apply, trusted, first try |
| Teardown | Addons destroy: 3 resources. Foundation destroy: 50 resources in one run, no errors, no rolling-upgrade block (AKS 6m04s, Managed Redis 2m47s); the four GitHub variables were deleted afterwards (Teardown step 5), so `main` stays green; only the state storage account remained |
| Not exercised | Growth overnight and over days (no run lasted more than about 40 minutes); behaviour after a node or gateway restart; the laptop script beside the simulator (it rotates `CF-001`..`CF-003`, so it needs the simulator off) |

## Results of the fourth real apply (the wrapper)

Date 2026-12-05, same subscription and region, driven by `scripts/azure-deploy.ps1` (first real use of the wrapper).

| Field | Value |
|---|---|
| Bugs found by the first run | The token check demanded 32 characters, which the runbook never required (then relaxed to at least 16, no whitespace; since raised to at least 32 characters with at least 12 different ones, because ADR 0010's unsalted hash without rate limiting assumes long random tokens). The addons plan prints `1 to import, 2 to add, ...`, which the plan-summary parser did not read, so it refused to apply (now counts imports). Both fixed before the second run |
| Cosmetic | Terraform's box-drawing characters showed as mojibake until the script set UTF-8 console output |
| Init, foundation, secrets, addons | Ran as designed; the secrets phase asked only for what was missing and the vault held the seven names; the addons apply imported the existing ingress controller, added two and changed one resource |
| Wait | All deployments ready and the certificate `True` within about 2 minutes, because an earlier attempt had already rolled everything out (all seven pods Running, 0 restarts) |
| Teardown | Addons destroy: 3 resources (Argo CD's three CRDs are kept by the Helm resource policy, harmless once the cluster is gone). Foundation destroy: 50 resources in one run, no errors, no rolling-upgrade block (AKS 5m39s, Managed Redis 3m07s); the watcher polled the AKS state every 30 seconds and never needed to act. The four GitHub variables were deleted (`gh variable list`: none), and `az group list` showed only `chargeflow-tfstate-rg` of the ChargeFlow groups |
| What remains | The report listed the state storage account and four soft-deleted Key Vaults (one per deployment so far, purgeable with `az keyvault purge`) |
| Not exercised | The rolling-upgrade watcher's cancel path, the images re-run path and a wait from a cold rollout (see the list at the top); the smoke test is not recorded here |
