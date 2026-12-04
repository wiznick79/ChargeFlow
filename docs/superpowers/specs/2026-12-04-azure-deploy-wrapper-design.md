# Azure deploy wrapper: design

Date 2026-12-04. Status: awaiting owner approval. Source runbook: `docs/azure.md` (steps 0-11, Teardown,
three real applies).

## Intent

The owner deploys the Azure stack before a demo and tears it down afterwards. Three manual runs cost about
30 minutes each plus three token prompts, and several traps cost time. `scripts/azure-deploy.ps1` turns the
runbook into a guided deploy and a guided teardown. The only thing left to the human is the typing of three
tokens at hidden prompts, plus the typed confirmations before apply/destroy.

## Goals

- One script, `pwsh scripts/azure-deploy.ps1 -Phase <phase>` (`#Requires -Version 7.4`, comment-based help,
  `-DryRun`, `-SelfTest`, secret masking, distinct exit codes, same style as `azure-smoke.ps1`).
- Phases, each runnable alone and idempotent: `Init`, `Foundation`, `Secrets`, `Addons`, `Images`, `Wait`,
  `Info`, `All` (= Foundation..Wait..Info), and `-Destroy` (addons, then foundation, then GitHub variables).
- Resumable: every phase first inspects reality (terraform outputs, Key Vault names, kubectl, gh) and skips
  or continues; a failed foundation apply is simply re-run.
- Encode the known traps (below) so they cannot cost time again.

## Non-goals / anti-goals

- Never deploys or destroys from this session; the real run is the owner's and gets recorded in
  `docs/azure.md` afterwards. Everything here is verified only by `-SelfTest` and `-DryRun`.
- Does not run `az login`, create the state storage (that stays `azure-bootstrap.ps1`; `Init` only records its
  result), run the smoke test, or print credentials.
- Anti-goal: any token, hash, seed or station secret on a command line, in an env var of a child process,
  in a file, in the transcript, or in `-DryRun` output.

## Decisions (owner, 2026-12-04)

| Question | Decision |
|---|---|
| Secrets step | The wrapper does it: hidden `Read-Host -AsSecureString` prompts for the 3 tokens, SHA-256 hex in memory, `az keyvault secret set` for the hashes (only hashes on a command line), `simulator-seed` (48 random bytes, base64) generated in memory and PUT to the vault data plane by REST. Names already in the vault are skipped unless `-RotateSecrets`. |
| Local config | Git-ignored `scripts/azure-deploy.local.json` (no secrets): state storage account, tenant id, expected subscription id, kubeconfig path, tfvars untouched. Written by `-Phase Init` (asks, or parses pasted `azure-bootstrap` flags), overridable by parameters. ACME email only from `TF_VAR_acme_email`; if unset the Addons phase prompts for it and passes it via env var of the terraform child only, never written. |
| Structure | One file, `scripts/azure-deploy.ps1`; pure helpers sit at the top and are covered by `-SelfTest`. (My call: no separate module, to match the one-file-per-script convention.) |
| Confirmation | After the plan summary each apply asks for a typed word; destroy asks for the resource group name typed exactly. `-Yes` skips the apply prompts only; destroy is skipped only with `-Yes -Destroy` given together. Wrong subscription is always a hard stop. |

## Behaviour per phase

- **Preflight (every phase)**: pwsh 7.4, tools on PATH (`az`, `terraform`, `gh`, `kubectl`), `az account show`
  subscription equals the expected one from the local config (else exit 10), `gh auth status`, config present.
- **Foundation**: `terraform init` (backend flags from config) then `plan -out` to a plan file in the
  terraform dir, show the `+/~/-` counts, confirm, `apply`, delete the plan file. A 403/RBAC-wait failure is
  recognised and reported as "re-run this phase" (exit 20). Then `gh variable set` for the four variables from
  outputs, then `az aks get-credentials --file <kubeconfig from config> --overwrite-existing` (never touches
  `~/.kube/config`; `KUBECONFIG` is set only for kubectl child processes).
- **Secrets**: lists vault names; prompts only for missing ones; verifies the seven names at the end.
  Needs `Key Vault Secrets Officer`, which the foundation grants (propagation retried).
- **Addons**: checks `NginxIngressController default` (prefix `nginx`, class `webapprouting.kubernetes.azure.com`;
  waits up to a few minutes if absent; refuses if different), init, plan with `-var state_storage_account_name`
  and `-var acme_server=production`, confirm, apply, delete the plan file. Reports `ingress_host`.
- **Images**: finds the latest `Images and cluster` run on `main` (`gh run list`), `gh run rerun`, watches it
  (`gh run watch`-style polling), reports failure with the log URL. If a run already succeeded after the variables
  were set it is not re-run unless `-Force`.
- **Wait**: `git pull --ff-only` is NOT done (the owner's checkout); instead waits for pods Ready, the Certificate
  `chargeflow-tls` Ready (up to ~15 min, shows elapsed), tolerating `Insufficient cpu` during the rollout.
- **Info**: prints ingress host, dashboard URL, the commands for the CF-004 station credential and the smoke test
  (`-StationId CF-004 -SimulatorRunning`), a reminder that Docker Desktop must run, and the demo-token reminder.
- **Destroy**: addons destroy, then foundation destroy as a background process; if it runs past 15 minutes, polls
  `az aks show` provisioning state; on `Failed` or a stuck delete runs `az vmss rolling-upgrade cancel` on the node
  resource group's scale set and `az aks delete --yes --no-wait`, then lets terraform continue / re-runs destroy.
  Then deletes the four GitHub variables (only after a successful foundation destroy, or when the AKS no longer
  exists), then reports what remains (state storage account, soft-deleted vault, `az keyvault list-deleted`) and
  that a destroyed demo costs nothing running.

## Traps encoded

SecureString never goes to a child `pwsh` (only `Read-Host` in-process, plain strings exist only in memory and are
cleared); separate kubeconfig; plan file deleted after use and `tfplan` added to `.gitignore` (today only
`*.tfplan` is ignored, so a bare `tfplan` is untracked-but-not-ignored); GitHub variables deleted on teardown;
rolling-upgrade hang; production ACME; Docker Desktop reminder; Let's Encrypt wait of 6-7 minutes; transient
`Insufficient cpu`.

## Exit codes

0 ok, 2 bad input/config, 3 self-test failure, 10 wrong or missing subscription/login, 11 tool missing,
12 user declined, 20 terraform failed (re-run hint), 21 secrets step incomplete, 22 ingress controller differs,
23 GitHub step failed, 24 CI run failed, 25 wait timed out, 26 teardown incomplete.

## Testing

`-SelfTest`: pure helpers (Get-Sha256Hex vs known vectors, seed length/base64, secret masking in command
formatting, plan-summary parser, rolling-upgrade decision, kubeconfig-path guard against `~/.kube/config`,
exit-code table, confirmation matcher, var-set argument builder, local-config validation). `-DryRun`: prints every
command with secrets masked (`***`), runs nothing, needs no login. Repo checks `helm-azure-check.ps1` and
`terraform-policy-check.ps1` must still pass.

## Docs

`docs/azure.md` "One-command deploy" section (manual steps stay the reference), README Azure section,
`deploy/terraform/README.md` pointer. No ADR: nothing here changes the architecture; the one real decision (the
wrapper handles tokens in-process) is recorded in the script header and the azure.md section. Everything not run
on Azure is listed as not verified.

## Not verifiable without a real run

Actual terraform/az/gh/kubectl output formats the parsers depend on, timing of the rolling-upgrade watcher, the
RBAC-wait recognition, `gh run rerun` semantics for a run that already succeeded, behaviour of hidden prompts in
the owner's terminal host.
