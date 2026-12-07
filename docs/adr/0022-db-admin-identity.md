# ADR 0022: The db-roles Job gets its own identity and vault

- Status: Accepted
- Date: 2026-12-07

## Context

[ADR 0021](0021-postgres-service-roles.md) gave every database service its own Postgres role. Only the
`db-roles` Job logs in as the Flexible Server administrator `chargeflow`. But ADR 0021 left one gap open in
its Consequences: every ChargeFlow pod on AKS could still read every Key Vault secret, the administrator's
password `db-password` included:

- one user-assigned identity, `<prefix>-workload`, was federated to the ServiceAccount `chargeflow/chargeflow`.
  Every service pod and the Job ran as that ServiceAccount;
- that identity held `Key Vault Secrets User` on the whole vault;
- one SecretProviderClass, `chargeflow-backends`, listed every secret, `db-password` included. Each service
  pod mounted it, so the password was a file in every pod (`/mnt/secrets-store/db-password`) and a key of the
  synced Secret `chargeflow-backends`. With the pod's ServiceAccount token, code in the pod could also fetch
  it from Key Vault directly.

Code running in any service pod (a dependency, an RCE) could therefore log in as the administrator and undo
ADR 0021: read or drop every schema, create roles.

Constraints:

- Terraform cannot create secret-scoped role assignments for the services' operator-made secrets
  (`api-token-sha256`, `ocpi-token-sha256`, `demo-token-sha256`, `simulator-seed`). Those are written by
  `scripts/azure-deploy.ps1` after the apply, and their values must not pass through Terraform state. So
  the services' identity keeps `Secrets User` on the whole main vault. A role scoped to that vault would
  still cover `db-password` as long as it lives there.
- An SPC (SecretProviderClass) has one `keyvaultName` and one `clientID`. With workload identity, the CSI
  driver exchanges the pod's own ServiceAccount token for that client id. The exchange succeeds only if the
  identity has a federated credential for exactly that ServiceAccount.
- No change can be tested against Azure from the development machine.

## Decision

1. **A second identity, `<prefix>-db-admin`** (`modules/identity`), federated to
   `system:serviceaccount:chargeflow:chargeflow-db-admin` (variable `db_admin_service_account`; a validation
   rejects the services' ServiceAccount name).
2. **A second Key Vault, the db-admin vault `<prefix>-dbkv-<suffix>`** (`module.keyvault_db_admin`, the same
   module, the same RBAC mode, soft delete and purge protection as the main vault). It holds what the Job
   reads, and nothing else:
   - `db-password`, the administrator's password, moved out of the main vault;
   - a copy of each `db-password-<role>`, written from the same `random_password` as the main vault's copy,
     so one apply always changes both.
   `Key Vault Secrets User` there goes to the db-admin identity only, and `Secrets Officer` to whoever runs
   Terraform. The services' identity has no role on it. The db-admin identity has no role on the main vault.
3. **The administrator's password is rotated once by this change** (a `keepers` value on
   `random_password.admin`), because every pod could read the old value. The server's
   `administrator_password` changes in the same apply. Only the Job and the operator's psql debug pod use it.
4. **The chart separates the Job from the services** (`templates/db-roles.yaml`, values
   `db.serviceRoles.keyVault`):
   - ServiceAccount `chargeflow-db-admin`, annotated with the db-admin client id;
   - SecretProviderClass `chargeflow-db-admin` on the db-admin vault, listing `db.secretKey` (`db-password`)
     and the five `db-password-<role>`. It has **no `secretObjects`**, so nothing it reads becomes a
     Kubernetes Secret: the files exist only in the Job's pod while it runs;
   - the Job runs as that ServiceAccount and mounts only that class.
   Both are in sync wave -2, before the Job (wave -1).
   The services' class `chargeflow-backends` no longer lists `db-password`. Listing it there with
   `db.serviceRoles.enabled` fails the render. So does a db-admin client id, ServiceAccount or class name equal
   to the services' one, or a missing db-admin client id or vault name.
5. **The values flow like the other per-environment values.** The Terraform outputs `db_admin_key_vault_name` and
   `db_admin_identity_client_id` go into the addons root's `environment.dbAdmin`, then into the root Application's
   values, and then into the chargeflow Application's parameters `db.serviceRoles.keyVault.name` and
   `.clientId`. There are now ten parameters instead of eight
   ([ADR 0016](0016-gitops-argocd.md)).
6. **Checks.**
   - `scripts/helm-azure-check.ps1` asserts that no service pod can mount `db-password`:
     - only `chargeflow-db-admin` lists it, with no `secretObjects`, the db-admin vault and client id;
     - every pod template other than `Job/db-roles` mounts only classes without it, and runs as neither
       that ServiceAccount nor that client id;
     - the services' synced Secret has no `db-password` key, and no Deployment references it;
     - the render fails for each misconfiguration in 4.
   - `scripts/argocd-check.ps1` expects the ten parameters.
   - `scripts/azure-deploy.ps1`'s Secrets phase fails if the main vault still holds `db-password`, and checks
     the db-admin vault's six names.

Considered and rejected:

- **Secret-scoped role assignments in one vault:** the db-admin identity could get a role on `db-password`
  alone, but the services' identity needs a vault-wide role (see Context), which also covers `db-password`.
- **The Job mounting both vaults** (the role passwords read from the main vault through secret-scoped roles):
  a second CSI volume and five role assignments, against a copy of five values that Terraform writes anyway.
  The copy keeps the db-admin identity off the main vault entirely.
- **One identity, ServiceAccount and SecretProviderClass per service**, so that a service could not read
  another's `db-password-<role>`. Not done now, for these reasons:
  - it needs five more identities, ServiceAccounts, classes and synced Secrets, and per-service
    `secretEnv` wiring;
  - the operator-made secrets would need role assignments made outside Terraform;
  - the gain would be small: every service that talks to Kafka holds the same `kafka-jaas` (a namespace-level
    Event Hubs connection string that can send to and read every topic), and most hold `redis-key`. A
    compromised service already reaches those shared back ends.
  Per-service isolation is worth doing together with per-service Event Hubs and Redis credentials. That is a
  follow-up.

## Consequences

- Code in a service pod cannot get the administrator's password:
  - it is not in the pod's mount or in any Kubernetes Secret;
  - the services' identity has no role on the db-admin vault;
  - the db-admin identity trusts only the Job's ServiceAccount token, and no service pod runs as that
    ServiceAccount. The ServiceAccounts have no Kubernetes RBAC to mint tokens for others.
  The worst case for a compromised service is ADR 0021's: its own schema, the schemas it reads, and the shared
  Kafka and Redis.
- **Still shared** (not closed here): every service can read every other service's `db-password-<role>`,
  `redis-key`, `kafka-jaas`, the three token hashes and `simulator-seed`, from its mount or with the shared
  identity. A stolen role password gives that role's privileges only (ADR 0021), not the administrator's.
- Anyone with `Secrets Officer` on the db-admin vault (the Terraform caller) can still read `db-password`, as
  before.
- **Applying this to an existing deployment** (docs/azure.md, "Moving the administrator password"):
  1. merge;
  2. apply the foundation: it creates the identity and the vault, moves and rotates `db-password`, and deletes
     the old secret in the main vault (soft-deleted, unreadable);
  3. apply the addons right after;
  4. sync.
  Between step 2 and step 3, Argo CD still renders the old chart, which lists `db-password` in
  `chargeflow-backends`. A pod (re)started in that window fails its mount; the running pods keep their
  mounted copy. Until step 3, the new chart cannot render (the two parameters are `required`), so Argo CD
  shows a ComparisonError and changes nothing.
- The synced Secret `chargeflow-backends` may keep a stale `db-password` key from before, holding the old,
  now rotated, password. The runbook checks for it and deletes the Secret if needed; the next mount
  recreates it.
- One more managed identity with a federated credential, and one more Key Vault. A standard vault has no
  fixed fee, only per-operation charges; the Job reads six secrets per sync.
- `terraform destroy` leaves both vaults soft-deleted while purge protection is on (README, "Destroy").
- **Not applied to Azure yet.** It is checked by `terraform validate`, tflint, checkov, the policy check,
  the chart render assertions, the Argo CD checks and the wrapper's self-test. The first apply must verify it
  (runbook checklist).
