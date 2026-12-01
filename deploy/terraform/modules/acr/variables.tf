variable "name" {
  description = "Registry name: alphanumeric, 5-50 characters, globally unique."
  type        = string

  validation {
    condition     = can(regex("^[a-zA-Z0-9]{5,50}$", var.name))
    error_message = "ACR names are 5-50 alphanumeric characters."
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

variable "pull_principal_ids" {
  description = "Principals (managed identities) that get AcrPull, keyed by a static name."
  type        = map(string)
  default     = {}
}

variable "push_principal_ids" {
  description = "Principals (managed identities) that get AcrPush, keyed by a static name."
  type        = map(string)
  default     = {}
}

variable "tags" {
  description = "Resource tags."
  type        = map(string)
  default     = {}
}
