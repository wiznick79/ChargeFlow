# Azure deploy wrapper Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans (inline) to implement this plan task-by-task.

**Goal:** `scripts/azure-deploy.ps1`, a phase-based guided deploy and teardown of the Azure stack.
**Architecture:** One PowerShell 7.4 file: pure helpers (unit-tested by `-SelfTest`), a command runner that
formats/masks/dry-runs every external call, then one function per phase. State is always read from reality.
**Tech Stack:** pwsh 7.4+, terraform 1.17, az, gh, kubectl.
**Spec:** `docs/superpowers/specs/2026-12-04-azure-deploy-wrapper-design.md`

## Global Constraints

- `#Requires -Version 7.4`; `Set-StrictMode -Version Latest`; `$ErrorActionPreference = 'Stop'`.
- Secrets (tokens, hashes, seed, station secret) never on a command line, in a file, in an env var of a child
  process, or in `-DryRun` output.
- Never touches `~/.kube/config`; plan files are deleted after use.
- Exit codes exactly as in the spec.
- Never run apply/destroy/az writes/gh variable changes in this session: tests are `-SelfTest` and `-DryRun` only.

## Review Focus

- Wrong subscription or not logged in: refuses with exit 10 before any write (test: `Test-SubscriptionMatch`).
- Local config missing/malformed or holds a placeholder: exit 2 with the fix (test: `Test-DeployConfig`).
- Kubeconfig path equal to `~/.kube/config`: refused (test: `Test-KubeconfigPath`).
- Token typed empty or with whitespace: rejected, re-prompted (test: `Test-TokenShape`).
- Destroy re-run after partial teardown (no outputs/state): phases skip cleanly, variables still deleted.

## Task 1: Helpers and self-test (test first)

**Files:** Create `scripts/azure-deploy.ps1`.
**Produces:** `Get-Sha256Hex([string])`, `New-SimulatorSeed() -> string`, `Test-TokenShape([string]) -> bool`
(>=32 chars, no whitespace), `Hide-Secret([string], [string[]])`, `Format-Command([string],[string[]],[string[]]) -> string`
(masks listed secret values), `Test-DeployConfig([pscustomobject]) -> string[]` (problems), `Test-KubeconfigPath([string]) -> bool`,
`Test-SubscriptionMatch([string],[string]) -> bool`, `Get-PlanCounts([string]) -> @{Add;Change;Destroy}`,
`Test-RbacWaitFailure([string]) -> bool` (403/Forbidden on keyvault secret), `Get-ConfirmationOk([string],[string]) -> bool` (exact, case-sensitive),
`Resolve-DestroyAction(provisioningState, minutesElapsed) -> 'Wait'|'CancelRollingUpgrade'|'Done'`, `$ExitCodes`.
- [ ] Write `Invoke-SelfTest` assertions for each helper (known SHA-256 vectors `abc`, empty; seed decodes to 48 bytes;
  plan line `Plan: 3 to add, 1 to change, 0 to destroy.`; `~/.kube/config` refused, `.kube/chargeflow-azure.config` accepted).
- [ ] Run `pwsh scripts/azure-deploy.ps1 -SelfTest`: FAIL (helpers missing). Implement helpers. Run: PASS.
- [ ] Commit.

## Task 2: Runner, config, preflight, DryRun

**Produces:** `Invoke-Native(Name, Args, -Secrets, -Capture, -AllowFailure, -Env)` (prints masked command, honours `-DryRun`,
returns stdout/exit code), `Read-DeployConfig`, `Confirm-Action(Prompt, Expected)` (honours `-Yes`), `Assert-Preflight`.
- [ ] Self-test: `Invoke-Native` in DryRun returns the dry-run value without running; masking of a secret argument.
- [ ] Implement; `-DryRun -Phase Foundation` with a sample config prints masked commands. Commit.

## Task 3: Foundation, Secrets, Addons

- [ ] `Invoke-InitPhase`, `Invoke-FoundationPhase` (init/plan/confirm/apply/cleanup, gh variables, kubeconfig),
  `Invoke-SecretsPhase` (hidden prompts in-process; REST for the seed), `Invoke-AddonsPhase` (ingress controller check, plan, apply).
- [ ] DryRun output reviewed for masking; commit.

## Task 4: Images, Wait, Info

- [ ] `Invoke-ImagesPhase` (`gh run list`/`rerun`/poll), `Invoke-WaitPhase` (pods, Certificate), `Invoke-InfoPhase`; commit.

## Task 5: Destroy

- [ ] `Invoke-DestroyPhase`: addons destroy, foundation destroy as a background job with the 15 minute AKS watcher
  (`Resolve-DestroyAction`), GitHub variable deletion, remaining-resources report; commit.

## Task 6: Docs and checks

- [ ] `.gitignore` (`tfplan`, `azure-deploy.local.json`), `scripts/azure-deploy.local.json.example`, docs/azure.md
  "One-command deploy", README Azure section, terraform README pointer, not-verified list.
- [ ] Run `-SelfTest`, `-DryRun` (each phase and `-Destroy`), `pwsh scripts/helm-azure-check.ps1`,
  `pwsh scripts/terraform-policy-check.ps1`; secret grep over the diff; review pass; commit.
