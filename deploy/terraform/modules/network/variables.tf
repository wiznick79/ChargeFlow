variable "name_prefix" {
  description = "Prefix of the resource names."
  type        = string
}

variable "location" {
  description = "Azure region."
  type        = string
}

variable "resource_group_name" {
  description = "Resource group."
  type        = string
}

variable "address_space" {
  description = "VNet address space, a /16."
  type        = string

  validation {
    condition     = can(cidrhost(var.address_space, 0)) && endswith(var.address_space, "/16")
    error_message = "address_space must be an IPv4 /16 CIDR."
  }
}

variable "tags" {
  description = "Resource tags."
  type        = map(string)
  default     = {}
}
