variable "location" {
  description = "Azure region for every resource."
  type        = string
  default     = "westeurope"
}

variable "name_prefix" {
  description = "Prefix of every resource name. Lowercase letters, digits and hyphens, 3-12 characters (Key Vault names are limited to 24)."
  type        = string
  default     = "chargeflow"

  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{1,10}[a-z0-9]$", var.name_prefix))
    error_message = "name_prefix must be 3-12 characters: lowercase letters, digits and hyphens, starting with a letter."
  }
}

variable "node_vm_size" {
  description = "VM size of the AKS system node pool. Standard_D2s_v5 (2 vCPU, 8 GiB, general purpose, not burstable): two of them hold the six services plus the add-ons with room for a rolling update."
  type        = string
  default     = "Standard_D2s_v5"
}

variable "node_count" {
  description = "Node count of the AKS system node pool (fixed, no autoscaler)."
  type        = number
  default     = 2

  validation {
    condition     = var.node_count >= 1 && var.node_count <= 10
    error_message = "node_count must be between 1 and 10."
  }
}

variable "kubernetes_version" {
  description = "AKS Kubernetes version (major.minor). null = the AKS default version of the region; patches follow automatic_upgrade_channel = patch."
  type        = string
  default     = null
}

variable "aks_authorized_ip_ranges" {
  description = "CIDRs allowed to reach the AKS API server. Empty = open to the internet (authentication still required). Set it to your own IP, e.g. [\"203.0.113.7/32\"]."
  type        = list(string)
  default     = []
}

variable "github_repository" {
  description = "GitHub repository <owner>/<repo> whose main branch may push images to ACR through OIDC."
  type        = string
  default     = "wiznick79/ChargeFlow"

  validation {
    condition     = can(regex("^[A-Za-z0-9-]+/[A-Za-z0-9._-]+$", var.github_repository))
    error_message = "github_repository must look like <owner>/<repo>."
  }
}

variable "github_oidc_subject" {
  description = "Exact `sub` claim GitHub puts in the OIDC token of a push to main. null = the default form repo:<github_repository>:ref:refs/heads/main. Set it when the repository uses the immutable subject format (GitHub: Settings > Actions > OIDC, or `gh api repos/<owner>/<repo>/actions/oidc/customization/sub` shows `use_immutable_subject: true` and a `sub_claim_prefix`); then the claim is <sub_claim_prefix>:ref:refs/heads/main."
  type        = string
  default     = null

  validation {
    condition     = var.github_oidc_subject == null || (startswith(coalesce(var.github_oidc_subject, "x"), "repo:") && endswith(coalesce(var.github_oidc_subject, "x"), ":ref:refs/heads/main"))
    error_message = "github_oidc_subject must start with repo: and end with :ref:refs/heads/main."
  }
}

variable "workload_namespace" {
  description = "Namespace the chart is deployed to (Argo CD destination, Task 10)."
  type        = string
  default     = "chargeflow"
}

variable "workload_service_account" {
  description = "ServiceAccount of the chart's pods (values.yaml secrets.keyVault.serviceAccountName)."
  type        = string
  default     = "chargeflow"
}

variable "db_admin_service_account" {
  description = "ServiceAccount of the chart's db-roles Job (values.yaml db.serviceRoles.keyVault.serviceAccountName), federated to the db-admin identity (ADR 0022). Must differ from workload_service_account."
  type        = string
  default     = "chargeflow-db-admin"

  validation {
    condition     = can(regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?$", var.db_admin_service_account))
    error_message = "db_admin_service_account must be a Kubernetes name: lowercase letters, digits and hyphens."
  }

  validation {
    condition     = var.db_admin_service_account != var.workload_service_account
    error_message = "db_admin_service_account must differ from workload_service_account: the services must not get the db-admin identity."
  }
}

variable "key_vault_purge_protection_enabled" {
  description = "Purge protection of both Key Vaults. Cannot be turned off once on; `terraform destroy` then leaves the vault soft-deleted for key_vault_soft_delete_retention_days (README, Destroy)."
  type        = bool
  default     = true
}

variable "key_vault_soft_delete_retention_days" {
  description = "Key Vault soft-delete retention (7-90 days). Can only be set when the vault is created."
  type        = number
  default     = 7

  validation {
    condition     = var.key_vault_soft_delete_retention_days >= 7 && var.key_vault_soft_delete_retention_days <= 90
    error_message = "key_vault_soft_delete_retention_days must be between 7 and 90."
  }
}

variable "vnet_address_space" {
  description = "Address space of the VNet. Must not overlap the AKS pod and service CIDRs (modules/aks)."
  type        = string
  default     = "10.40.0.0/16"
}

# Cost levers of the data services (Task 9). Prices are not listed here: check the Azure pricing pages.

variable "postgres_sku_name" {
  description = "PostgreSQL Flexible Server compute SKU. B_Standard_B1ms = Burstable, 1 vCore, 2 GiB."
  type        = string
  default     = "B_Standard_B1ms"
}

variable "postgres_storage_mb" {
  description = "PostgreSQL storage in MiB (32768 = smallest; auto-grow is on, shrinking is impossible)."
  type        = number
  default     = 32768
}

variable "postgres_backup_retention_days" {
  description = "PostgreSQL point-in-time restore window, 7-35 days."
  type        = number
  default     = 7
}

variable "redis_sku_name" {
  description = "Azure Managed Redis SKU. Balanced_B0 is the smallest; the NoCluster policy needs 25 GB or less."
  type        = string
  default     = "Balanced_B0"
}

variable "redis_high_availability_enabled" {
  description = "Managed Redis replication. Required for persistence; false forces a new instance and needs redis_persistence = \"none\" (dev/test only)."
  type        = bool
  default     = true
}

variable "redis_persistence" {
  description = "Managed Redis persistence: aof (closest to the kind StatefulSet's AOF), rdb (hourly snapshot) or none."
  type        = string
  default     = "aof"
}

variable "eventhubs_capacity" {
  description = "Event Hubs Standard throughput units (1-40; auto-inflate off)."
  type        = number
  default     = 1
}

variable "tags" {
  description = "Tags added to every resource that supports them."
  type        = map(string)
  default = {
    project    = "chargeflow"
    managed-by = "terraform"
  }
}
