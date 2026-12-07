variable "location" {
  description = "Azure region."
  type        = string
}

variable "resource_group_name" {
  description = "Resource group."
  type        = string
}

variable "workload_identity_name" {
  description = "Name of the identity used by the chart's pods."
  type        = string
}

variable "aks_oidc_issuer_url" {
  description = "OIDC issuer URL of the AKS cluster."
  type        = string
}

variable "workload_subject" {
  description = "Token subject of the ServiceAccount, system:serviceaccount:<namespace>:<name>."
  type        = string

  validation {
    condition     = can(regex("^system:serviceaccount:[a-z0-9-]+:[a-z0-9-]+$", var.workload_subject))
    error_message = "workload_subject must be system:serviceaccount:<namespace>:<name>."
  }
}

variable "db_admin_identity_name" {
  description = "Name of the identity used by the db-roles Job (ADR 0022)."
  type        = string
}

variable "db_admin_subject" {
  description = "Token subject of the db-roles Job's ServiceAccount, system:serviceaccount:<namespace>:<name>. Must differ from workload_subject."
  type        = string

  validation {
    condition     = can(regex("^system:serviceaccount:[a-z0-9-]+:[a-z0-9-]+$", var.db_admin_subject))
    error_message = "db_admin_subject must be system:serviceaccount:<namespace>:<name>."
  }
}

variable "github_identity_name" {
  description = "Name of the identity GitHub Actions logs in as."
  type        = string
}

variable "github_subject" {
  description = "GitHub OIDC token subject, e.g. repo:<owner>/<repo>:ref:refs/heads/main."
  type        = string

  validation {
    condition     = startswith(var.github_subject, "repo:")
    error_message = "github_subject must start with repo:."
  }
}

variable "tags" {
  description = "Resource tags."
  type        = map(string)
  default     = {}
}
