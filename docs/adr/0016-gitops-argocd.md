# ADR 0016: GitOps with Argo CD, app-of-apps and image promotion by commit

- Status: Accepted
- Date: 2026-12-01

## Context

Terraform (ADR 0015, Tasks 8-9) creates the Azure resources, and the chart (`deploy/helm/chargeflow`
with `values-azure.yaml`) knows how to run on them, but something has to install the chart on AKS, keep
it in sync with git and roll out new images. Plan decision 7 chose Argo CD, installed by a separate
Terraform `addons` root, an app-of-apps in `deploy/argocd/`, automated sync with prune and self-heal, and
promotion by a CI commit of the image tag. This ADR records how that is built and what it costs.

Constraints: the eight per-environment chart values (`global.imageRegistry`, `ingress.host`,
`secrets.keyVault.{name,tenantId,clientId}`, `azure.{postgresHost,redisHost,eventHubsNamespace}`) are
Terraform outputs and must not be copied into git by hand; no secret in git or in Terraform outputs; CI
gets no cluster credentials; the first apply is done by a human.

## Decision

### Pull, not push: CI never touches the cluster

Argo CD runs in the cluster and pulls this repository (`main`). CI builds, scans and pushes images, then
commits the new tag to git; it never holds a kubeconfig, never runs `helm upgrade` or `kubectl`, and the
cluster API needs no inbound access from GitHub. The cluster's desired state is always a commit on
`main`, so "what is deployed" is answered by `git log`, drift (a manual `kubectl edit`) is reverted by
self-heal, and the CI identity's blast radius is `AcrPush` on one registry.

### Pieces and order

```
deploy/terraform           (foundation + data, Tasks 8-9)       terraform apply   (human)
deploy/terraform/addons    Argo CD + root Application + DNS label   terraform apply   (human)
  -> Argo CD syncs deploy/argocd/root-app.yaml -> deploy/argocd/apps (Helm chart)
       wave -2  Application cert-manager    chart cert-manager v1.21.3 (charts.jetstack.io), crds.enabled
       wave -1  Application cluster-issuer  deploy/argocd/charts/cluster-issuer -> ClusterIssuer letsencrypt
       wave  0  Application chargeflow      deploy/helm/chargeflow, values-azure.yaml + ../../azure/image-tag.yaml
```

- **Separate `addons` root** (ADR 0015): the helm and kubernetes providers need the cluster's endpoint and
  credentials at plan time. The addons root reads them with `data "azurerm_kubernetes_cluster"` from the
  cluster the foundation created (local accounts, `kube_config`), so each root's plan is honest.
- **Argo CD** via `helm_release` (chart `argo-cd` 10.20.2 = Argo CD v3.6.3, versions checked against
  Artifact Hub and the argo-cd GitHub releases on 2026-12-01), namespace `argocd`,
  `fullnameOverride: argocd`.
- **Root Application** via a second `helm_release` of the official `argocd-apps` chart (2.0.10) that
  depends on the first. A `kubernetes_manifest` for the Application would need the Application CRD at
  **plan** time, which a fresh cluster does not have until Argo CD is installed, so the first plan would
  fail; a Helm release is only rendered and applied at apply time, after `helm_release.argocd` (with
  `wait = true`) finished. No `kubectl` provider, no two-step apply.
- **cert-manager and the ClusterIssuer are Argo-managed**, not Terraform releases: they are ordinary
  cluster software that Argo CD keeps in sync and upgrades through a git change, and the ClusterIssuer's
  CRD only exists after cert-manager, which sync waves express directly. Terraform installs only what
  Argo CD cannot install for itself (Argo CD and the root app) plus the DNS label below.

### How the environment values reach Argo CD

The addons root reads the foundation's state outputs with `terraform_remote_state` (azurerm backend,
Entra ID auth, the same storage account; `state_storage_account_name` is its only required input besides
`acme_email`) and passes them, plus the ACME settings, as the root Application's
`spec.source.helm.valuesObject`. The app-of-apps chart turns them into the chargeflow Application's eight
`helm.parameters` (`forceString`) and the ClusterIssuer Application's values. So:

- git holds only the shape (`root-app.yaml`, the apps chart with empty values whose templates `required`
  every environment value, the issuer chart); no host, id, email or tag of an environment;
- the values are always the current outputs: a re-created Key Vault or registry name is picked up by the
  next addons apply, with no copy step to forget;
- they are visible in the Argo CD UI as the Application's parameters (none is secret).

`root-app.yaml` is the single definition of the root app: Terraform `yamldecode`s it and adds only
`helm.valuesObject`, and `scripts/argocd-check.ps1` validates the same file.

Variables were the alternative (copy the outputs into `terraform.tfvars` of the addons root): no read
access to the foundation state needed, but exactly the hand-copy step the plan wants to avoid. Whoever
applies the addons root already needs data-plane access to the state account for its own backend, so
`terraform_remote_state` adds no new permission. It reads outputs only; the foundation state's sensitive
attributes are not exposed through it.

**`ingress.host`** is not a foundation output: the public name is the Azure-provided
`<dns_label>.<location>.cloudapp.azure.com` of the ingress load balancer IP, which the web application
routing add-on creates. The addons root sets the label (`dns_label`, default `chargeflow-<name_suffix>`,
unique per deployment through the foundation's random suffix) as the load balancer annotation
`service.beta.kubernetes.io/azure-dns-label-name` on the add-on's `NginxIngressController` `default`
(class `webapprouting.kubernetes.azure.com`). Microsoft documents that in the add-on's default mode
`AnnotationControlled` the default controller's `loadBalancerAnnotations` may be edited. The object exists
before the addons apply, so it is brought in with an `import` block and a `kubernetes_manifest` that
server-side-applies only `ingressClassName`, `controllerNamePrefix` (the add-on's own values) and the
annotation. Its CRD is installed by the add-on, so unlike Argo CD's CRDs it is present at plan time. The
host is computed from the same label and output as `ingress_host`.

### Sync waves and health

Argo CD applies a sync's resources wave by wave and waits for each wave to be healthy before the next.
Since Argo CD 1.8 an `Application` has no health check of its own, so the waves of an app-of-apps would
not wait for the child apps; the Argo CD values restore the documented Lua health check for
`argoproj.io/Application` (`configs.cm`). Result: cert-manager (and its webhook) is Healthy before the
ClusterIssuer is created, and the issuer is Ready before the chart's Ingress asks for a certificate.
`scripts/argocd-check.ps1` asserts cert-manager < cluster-issuer < chargeflow.

Every child Application syncs automatically with `prune` and `selfHeal`, has the
`resources-finalizer.argocd.argoproj.io` finalizer (deleting the Application deletes its resources) and
no `ignoreDifferences`: nothing in the rendered chart is mutated by a controller in a way that would
fight self-heal (no HPA, the chart sets `replicas`), so no difference needs ignoring; add one only with
a concrete diff in hand. The chargeflow and cert-manager apps create their namespaces
(`CreateNamespace=true`); cert-manager syncs server-side (`ServerSideApply=true`) because its CRDs are
large for client-side apply's last-applied annotation.

### Let's Encrypt staging vs production

The ClusterIssuer is always named `letsencrypt` (the chart's Ingress annotation), ACME HTTP-01 with the
solver Ingress on class `webapprouting.kubernetes.azure.com`. Its directory comes from the addons
variable `acme_server`, **default `staging`**: Let's Encrypt production enforces rate limits (failed
validations and duplicate certificates per week), and the first apply is when DNS, port 80 and the solver
are least likely to be right. Staging certificates are untrusted (browsers and `curl` warn) but prove
the whole path. Each server has its own ACME account key Secret (`letsencrypt-<server>-account`).

The account email comes from the variable `acme_email` (no default, git-ignored `terraform.tfvars` or
`TF_VAR_acme_email`); no email is committed (`argocd-check.ps1` fails on an email literal under
`deploy/argocd`).

**Switch to production** once `kubectl -n chargeflow get certificate` shows a Ready staging certificate:
set `acme_server = "production"`, `terraform apply` the addons root (the root app's values change, Argo
CD updates the issuer), then make cert-manager reissue, because the Certificate's issuer name did not
change: `kubectl -n chargeflow delete secret chargeflow-tls` (or `cmctl renew -n chargeflow
chargeflow-tls`).

### Argo CD exposure and access

- **Not public**: every Argo CD Service is `ClusterIP`, no Ingress (plan decision 5: Argo CD stays on
  `kubectl port-forward`). Access: `kubectl -n argocd port-forward svc/argocd-server 8080:443`, then
  `https://localhost:8080` (the addons output `argocd_port_forward`).
- **`server.insecure` stays `false`** (chart default): there is no TLS-terminating Ingress in front that
  would justify plain HTTP; the server's self-signed certificate is only seen through the port-forward.
- **Admin password**: Argo CD generates it into the Secret `argocd/argocd-initial-admin-secret`. Terraform
  never reads or outputs it. The operator reads it once
  (`kubectl -n argocd get secret argocd-initial-admin-secret -o jsonpath='{.data.password}'`, base64-decode),
  logs in as `admin`, changes it (`argocd account update-password`) and deletes that Secret.
- **RBAC**: chart default (`policy.default` empty: only the local `admin` user can do anything). No SSO
  (Dex off) and no notifications controller, to save capacity on two nodes.
- **Repository access**: this repository is public (anonymous GitHub API: `visibility: public`, checked
  2026-12-01), so Argo CD needs no repository credentials. If it ever becomes private, the operator creates a
  repository Secret (label `argocd.argoproj.io/secret-type: repository`, a read-only deploy key or
  fine-grained token) with `kubectl` or the `argocd` CLI; it must never be a Terraform variable (it would
  land in plan and state) or a file in git.

### Image promotion by commit

`.github/workflows/images.yml`, on a push to `main` once the repository **variables** `AZURE_CLIENT_ID`,
`AZURE_TENANT_ID`, `AZURE_SUBSCRIPTION_ID` and `ACR_LOGIN_SERVER` are set (from the Terraform outputs
`github_oidc_client_id`, `tenant_id`, `subscription_id`, `acr_login_server`; no secrets):

1. `images` (matrix, one per service): build, Trivy scan, push to GHCR as before, then `azure/login@v3`
   (OIDC; the federated credential trusts `repo:<owner>/<repo>:ref:refs/heads/main` only) and
   `az acr login`, re-tag **the scanned image** to `<acr>/chargeflow-<module>:<full commit SHA>` and push.
   `id-token: write` is granted to this job only. `az acr login` was chosen over
   `docker/login-action` + `az acr login --expose-token` because it is one command with the session
   azure/login already created, and no token passes through the workflow's environment.
2. `promote` (`needs: images`, so only when every image of the commit is in ACR; `contents: write`
   scoped to this job; `concurrency: promote`, not cancelled): checks out `main`,
   `scripts/promote-tag.ps1 -Sha $GITHUB_SHA` rewrites `deploy/azure/image-tag.yaml` (keeps its header,
   rejects anything but 40 lowercase hex characters, idempotent), and commits
   `chore(deploy): promote <short sha> [skip ci]` as `github-actions[bot]`, pushing to `main` with up to
   three rebase-and-retry attempts. Argo CD sees the commit within its polling interval (120 s plus jitter
   by default) and rolls the Deployments to the new tag.

**No loop, three times over**: pushes made with `GITHUB_TOKEN` never start workflows (GitHub's rule);
the commit message carries `[skip ci]`; and `images.yml` ignores pushes that change only
`deploy/azure/image-tag.yaml` (`paths-ignore`). The job also never runs on `pull_request` and is skipped
while `AZURE_CLIENT_ID` is empty, so the repository works unchanged before Azure exists.

**Trade-off of committing the tag**: every release adds a bot commit to `main` and needs write access for
CI, in exchange for the deployed version living in git (auditable, reviewable, revertable) and CI never
needing the cluster. The alternative, Argo CD Image Updater watching ACR, keeps CI out of git but puts
registry credentials and a write-back mechanism in the cluster and makes "what is deployed" a registry
question; not worth it for one environment.

**Branch protection**: the promote push goes straight to `main` with `GITHUB_TOKEN`. If `main` gets a rule
that requires pull requests or status checks, that push is rejected. Classic branch protection cannot
exempt `GITHUB_TOKEN`; the options are a repository ruleset whose bypass list allows the actor that
pushes (for example a dedicated GitHub App whose token the job then uses instead of `GITHUB_TOKEN`), or
keeping `main` without a pull-request requirement for this path. Whichever is chosen, it is a repository
setting made by the owner, not something in this repository.

**Rollback** = `git revert <promote commit>` on `main` (or a commit that sets an earlier SHA): Argo CD
syncs the old tag; the images still exist in ACR. The revert touches only `image-tag.yaml`, so
`images.yml` does not run and cannot re-promote over it; the next real change on `main` promotes its own
SHA again. A broken chart change is rolled back the same way, by reverting that commit.

## What is not automated

- **Every `terraform apply`** (foundation, data, addons) is a human step; agents and CI run static checks
  only (fmt, init without backend, validate, tflint, checkov, `argocd-check.ps1`, actionlint).
- Setting the operator secrets (`api-token-sha256`, `ocpi-token-sha256`, and since ADR 0018
  `demo-token-sha256`) **before** Argo CD syncs the
  chart (pods hang in `ContainerCreating` until they exist), setting the four GitHub repository variables,
  switching ACME to production, reading and rotating the Argo CD admin password.
- Until the first promotion, `image-tag.yaml` holds `bootstrap`, which is not an image in ACR: the
  chargeflow app syncs but its pods show `ImagePullBackOff` until the first push to `main` after the
  variables are set. That is expected; the next `main` build fixes it.

## Destroy

`terraform destroy` of the addons root uninstalls the root Application (no finalizer on it, so the child
apps and workloads stay) and Argo CD, and deletes the imported `NginxIngressController` `default` (in
`AnnotationControlled` mode the add-on is expected to recreate it, without the DNS label; unverified). The
real teardown is the foundation's `terraform destroy`, which removes the cluster with everything in it.

## Consequences

- Deployment state is a commit on `main`; rollback is a revert; drift is healed.
- One more Terraform root with its own state key (`chargeflow-addons.tfstate`) and providers (helm 3.3,
  kubernetes 3.6, azurerm 4.81). Its state contains the cluster's client certificate and key (read by the
  data source), so it lives in the same Entra-only storage account as the foundation state.
- Argo CD polls GitHub (no webhook, the UI is not public), so a promotion takes up to about three minutes
  to start rolling.
- `main` receives a bot commit per release; branch protection must allow it (above).
- The web application routing add-on's NGINX is in Microsoft's retirement path for ingress-nginx (security
  patches announced through November 2026, Gateway API recommended); ADR 0015's ingress choice should be
  revisited, which would also move the DNS label to the new gateway's Service.
