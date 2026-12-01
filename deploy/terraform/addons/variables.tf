# Where the foundation root (deploy/terraform) keeps its state: the account printed by
# scripts/azure-bootstrap.ps1. Read with Entra ID auth (use_azuread_auth), like the backend itself.
variable "state_storage_account_name" {
  description = "Storage account of the Terraform state (scripts/azure-bootstrap.ps1). The foundation outputs are read from it."
  type        = string

  validation {
    condition     = can(regex("^[a-z0-9]{3,24}$", var.state_storage_account_name))
    error_message = "state_storage_account_name must be 3-24 lowercase letters and digits."
  }
}

variable "state_container_name" {
  description = "Blob container of the Terraform state."
  type        = string
  default     = "tfstate"
}

variable "foundation_state_key" {
  description = "State key of the foundation root (deploy/terraform)."
  type        = string
  default     = "chargeflow.tfstate"
}

variable "acme_email" {
  description = "Contact email of the Let's Encrypt account (expiry and problem notices). Not committed: set it in terraform.tfvars (git-ignored) or TF_VAR_acme_email."
  type        = string

  validation {
    condition     = can(regex("^[^@[:space:]]+@[^@[:space:]]+\\.[^@[:space:]]+$", var.acme_email))
    error_message = "acme_email must be an email address."
  }
}

variable "acme_server" {
  description = "Let's Encrypt directory of the ClusterIssuer letsencrypt: staging (untrusted certificates, generous rate limits) or production (trusted, strict rate limits). Switch to production only after staging issued a certificate (ADR 0016)."
  type        = string
  default     = "staging"

  validation {
    condition     = contains(["staging", "production"], var.acme_server)
    error_message = "acme_server must be staging or production."
  }
}

variable "dns_label" {
  description = "DNS label of the ingress public IP: the public host is <dns_label>.<location>.cloudapp.azure.com. null = chargeflow-<name_suffix> (the foundation's random suffix, so unique per deployment)."
  type        = string
  default     = null

  validation {
    condition     = var.dns_label == null || can(regex("^[a-z][a-z0-9-]{1,61}[a-z0-9]$", var.dns_label))
    error_message = "dns_label must be 3-63 lowercase letters, digits and hyphens, starting with a letter."
  }
}

variable "argocd_chart_version" {
  description = "argo-cd Helm chart version (https://argoproj.github.io/argo-helm). 10.20.2 = Argo CD v3.6.3, checked 2026-12-01."
  type        = string
  default     = "10.20.2"
}

variable "argocd_apps_chart_version" {
  description = "argocd-apps Helm chart version (same repository); it installs the root Application."
  type        = string
  default     = "2.0.10"
}
