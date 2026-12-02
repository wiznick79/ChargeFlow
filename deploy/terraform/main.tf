# ChargeFlow on Azure: the foundation (Task 8: network, AKS, ACR, Key Vault and the two federated
# identities) and the data services (Task 9, data.tf: Postgres, Managed Redis, Event Hubs on the
# subnets and private DNS zones of module.network). Argo CD lives in the separate `addons` root
# (Task 10), applied after this one; cert-manager is synced by Argo CD. See README.md, ADR 0015 and 0016.

data "azurerm_client_config" "current" {}

# Suffix for the globally unique names (ACR, Key Vault). Stored in state, so it is stable across runs.
resource "random_string" "suffix" {
  length  = 6
  lower   = true
  upper   = false
  numeric = true
  special = false
}

locals {
  suffix = random_string.suffix.result
  tags   = var.tags

  # ServiceAccount token subject of the chart's pods (values-azure.yaml, secrets.keyVault).
  workload_subject = "system:serviceaccount:${var.workload_namespace}:${var.workload_service_account}"
  # GitHub Actions token subject for pushes on main (Task 10 images.yml). The default form can be
  # overridden for repositories that use GitHub's immutable subject format (var.github_oidc_subject).
  github_subject = coalesce(var.github_oidc_subject, "repo:${var.github_repository}:ref:refs/heads/main")
}

resource "azurerm_resource_group" "main" {
  name     = "${var.name_prefix}-rg"
  location = var.location
  tags     = local.tags
}

module "network" {
  source = "./modules/network"

  name_prefix         = var.name_prefix
  location            = var.location
  resource_group_name = azurerm_resource_group.main.name
  address_space       = var.vnet_address_space
  tags                = local.tags
}

module "aks" {
  source = "./modules/aks"

  name                 = "${var.name_prefix}-aks"
  location             = var.location
  resource_group_name  = azurerm_resource_group.main.name
  subnet_id            = module.network.aks_subnet_id
  node_vm_size         = var.node_vm_size
  node_count           = var.node_count
  kubernetes_version   = var.kubernetes_version
  authorized_ip_ranges = var.aks_authorized_ip_ranges
  tags                 = local.tags
}

module "identity" {
  source = "./modules/identity"

  location            = var.location
  resource_group_name = azurerm_resource_group.main.name
  tags                = local.tags

  workload_identity_name = "${var.name_prefix}-workload"
  aks_oidc_issuer_url    = module.aks.oidc_issuer_url
  workload_subject       = local.workload_subject

  github_identity_name = "${var.name_prefix}-github"
  github_subject       = local.github_subject
}

module "acr" {
  source = "./modules/acr"

  # Alphanumeric only, 5-50 characters, globally unique.
  name                = "${replace(var.name_prefix, "-", "")}acr${local.suffix}"
  location            = var.location
  resource_group_name = azurerm_resource_group.main.name
  tags                = local.tags

  pull_principal_ids = {
    aks_kubelet = module.aks.kubelet_object_id
  }
  push_principal_ids = {
    github = module.identity.github_principal_id
  }
}

module "keyvault" {
  source = "./modules/keyvault"

  # 3-24 characters, globally unique.
  name                       = "${var.name_prefix}-kv-${local.suffix}"
  location                   = var.location
  resource_group_name        = azurerm_resource_group.main.name
  tenant_id                  = data.azurerm_client_config.current.tenant_id
  purge_protection_enabled   = var.key_vault_purge_protection_enabled
  soft_delete_retention_days = var.key_vault_soft_delete_retention_days
  tags                       = local.tags

  # Whoever runs Terraform writes the secrets (Task 9 from Terraform, or by hand).
  secrets_officer_principal_ids = {
    terraform_caller = data.azurerm_client_config.current.object_id
  }
  # The CSI driver reads them as the chart's workload identity.
  secrets_user_principal_ids = {
    workload = module.identity.workload_principal_id
  }
}
