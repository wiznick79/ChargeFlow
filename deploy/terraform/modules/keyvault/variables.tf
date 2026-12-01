variable "name" {
  description = "Vault name: 3-24 characters, letters, digits and hyphens, globally unique."
  type        = string

  validation {
    condition     = can(regex("^[a-zA-Z][a-zA-Z0-9-]{1,22}[a-zA-Z0-9]$", var.name))
    error_message = "Key Vault names are 3-24 characters: letters, digits and hyphens, starting with a letter."
  }
}

variable "location" {
  description = "Azure region."
  type        = string
}

variable "resource_group_name" {
  description = "Resource group."
  type        = string
}

variable "tenant_id" {
  description = "Entra tenant id of the vault."
  type        = string
}

variable "purge_protection_enabled" {
  description = "Purge protection (cannot be disabled once enabled)."
  type        = bool
  default     = true
}

variable "soft_delete_retention_days" {
  description = "Soft-delete retention, 7-90 days, set once at creation."
  type        = number
  default     = 7
}

variable "secrets_officer_principal_ids" {
  description = "Principals that get Key Vault Secrets Officer, keyed by a static name."
  type        = map(string)
  default     = {}
}

variable "secrets_user_principal_ids" {
  description = "Managed identities that get Key Vault Secrets User, keyed by a static name."
  type        = map(string)
  default     = {}
}

variable "tags" {
  description = "Resource tags."
  type        = map(string)
  default     = {}
}
