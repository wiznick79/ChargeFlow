variable "name" {
  description = "Server name: lowercase letters, digits and hyphens, 3-63 characters, globally unique (<name>.postgres.database.azure.com)."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$", var.name))
    error_message = "Flexible server names are 3-63 lowercase letters, digits and hyphens, not starting or ending with a hyphen."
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

variable "delegated_subnet_id" {
  description = "Subnet delegated to Microsoft.DBforPostgreSQL/flexibleServers (private access, VNet integration)."
  type        = string
}

variable "private_dns_zone_id" {
  description = "Private DNS zone (ending in .postgres.database.azure.com) linked to the VNet; the server registers its A record there."
  type        = string
}

variable "sku_name" {
  description = "Compute SKU, <tier>_<size>. B_Standard_B1ms = Burstable, 1 vCore, 2 GiB (cost lever)."
  type        = string
  default     = "B_Standard_B1ms"
}

variable "storage_mb" {
  description = "Storage in MiB; 32768 is the smallest size. Storage can grow later, never shrink."
  type        = number
  default     = 32768
}

variable "backup_retention_days" {
  description = "Point-in-time restore window, 7-35 days (7 is the minimum)."
  type        = number
  default     = 7

  validation {
    condition     = var.backup_retention_days >= 7 && var.backup_retention_days <= 35
    error_message = "backup_retention_days must be between 7 and 35."
  }
}

variable "key_vault_id" {
  description = "Main Key Vault, read by the services: the role passwords are written to it as `db-password-<role>`. Pass it through the root's time_sleep so the write waits for the RBAC role to propagate."
  type        = string
}

variable "admin_key_vault_id" {
  description = "db-admin Key Vault, read only by the db-roles Job (ADR 0022): `db-password` and a copy of every `db-password-<role>`. Pass it through the root's time_sleep, as key_vault_id."
  type        = string
}

variable "tags" {
  description = "Resource tags."
  type        = map(string)
  default     = {}
}

variable "service_roles" {
  description = "Service roles of the chart (services.<name>.dbRole); each gets a password in Key Vault as db-password-<role>."
  type        = set(string)
  default     = ["session", "billing", "ocpi", "anomaly", "dashboard"]

  validation {
    condition     = alltrue([for r in var.service_roles : can(regex("^[a-z]+$", r))])
    error_message = "service_roles must be lowercase letters only (Postgres role chargeflow_<role>, Key Vault db-password-<role>)."
  }
}
