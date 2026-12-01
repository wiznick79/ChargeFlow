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

variable "key_vault_purge_protection_enabled" {
  description = "Key Vault purge protection. Cannot be turned off once on; `terraform destroy` then leaves the vault soft-deleted for key_vault_soft_delete_retention_days (README, Destroy)."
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

variable "tags" {
  description = "Tags added to every resource that supports them."
  type        = map(string)
  default = {
    project    = "chargeflow"
    managed-by = "terraform"
  }
}
