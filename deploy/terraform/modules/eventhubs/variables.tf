variable "name" {
  description = "Namespace name: 6-50 letters, digits and hyphens, starting with a letter, globally unique (<name>.servicebus.windows.net)."
  type        = string

  validation {
    condition     = can(regex("^[a-zA-Z][a-zA-Z0-9-]{4,48}[a-zA-Z0-9]$", var.name))
    error_message = "Event Hubs namespace names are 6-50 letters, digits and hyphens, starting with a letter and ending with a letter or digit."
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

variable "capacity" {
  description = "Throughput units of the Standard namespace (1 TU = 1 MB/s or 1000 events/s in; cost lever)."
  type        = number
  default     = 1

  validation {
    condition     = var.capacity >= 1 && var.capacity <= 40
    error_message = "capacity must be between 1 and 40 throughput units."
  }
}

variable "event_hubs" {
  description = "Event hubs (= Kafka topics) by name, with their partition count. Partitions cannot be changed on Standard after creation."
  type        = map(object({ partitions = number }))

  validation {
    condition     = alltrue([for hub in values(var.event_hubs) : hub.partitions >= 1 && hub.partitions <= 32])
    error_message = "Standard event hubs have 1-32 partitions."
  }
}

variable "message_retention_days" {
  description = "Retention of every event hub in days (Standard: 1-7)."
  type        = number
  default     = 1

  validation {
    condition     = var.message_retention_days >= 1 && var.message_retention_days <= 7
    error_message = "message_retention_days must be between 1 and 7 on Standard."
  }
}

variable "private_endpoint_subnet_id" {
  description = "Subnet for the private endpoint."
  type        = string
}

variable "private_dns_zone_id" {
  description = "Private DNS zone privatelink.servicebus.windows.net linked to the VNet."
  type        = string
}

variable "key_vault_id" {
  description = "Key Vault the Kafka JAAS line is written to as `kafka-jaas`. Pass it through the root's time_sleep so the write waits for the RBAC role to propagate."
  type        = string
}

variable "tags" {
  description = "Resource tags."
  type        = map(string)
  default     = {}
}
