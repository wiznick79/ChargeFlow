variable "name" {
  description = "Managed Redis name: letters, digits and hyphens, 3-60 characters, globally unique (<name>.<region>.redis.azure.net)."
  type        = string

  validation {
    condition     = can(regex("^[a-zA-Z0-9][a-zA-Z0-9-]{1,58}[a-zA-Z0-9]$", var.name))
    error_message = "Managed Redis names are 3-60 letters, digits and hyphens, not starting or ending with a hyphen."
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

variable "sku_name" {
  description = "Managed Redis SKU (cost lever). Balanced_B0 is the smallest; NoCluster (see main.tf) needs a size of 25 GB or less."
  type        = string
  default     = "Balanced_B0"
}

variable "high_availability_enabled" {
  description = "Replicated primary/replica shards. Required for any persistence; turning it off forces a new instance and drops persistence (cost lever, dev/test only)."
  type        = bool
  default     = true
}

variable "persistence" {
  description = "Data persistence: \"aof\" (every write, flushed once per second), \"rdb\" (hourly snapshot) or \"none\". Needs high availability."
  type        = string
  default     = "aof"

  validation {
    condition     = contains(["aof", "rdb", "none"], var.persistence)
    error_message = "persistence must be aof, rdb or none."
  }

  validation {
    condition     = var.persistence == "none" || var.high_availability_enabled
    error_message = "Managed Redis persistence requires high_availability_enabled = true."
  }
}

variable "private_endpoint_subnet_id" {
  description = "Subnet for the private endpoint."
  type        = string
}

variable "private_dns_zone_id" {
  description = "Private DNS zone privatelink.redis.azure.net linked to the VNet."
  type        = string
}

variable "key_vault_id" {
  description = "Key Vault the access key is written to as `redis-key`. Pass it through the root's time_sleep so the write waits for the RBAC role to propagate."
  type        = string
}

variable "tags" {
  description = "Resource tags."
  type        = map(string)
  default     = {}
}
