# Three user-assigned identities, all without secrets (federated credentials only):
#   workload  the services' ServiceAccount (AKS OIDC issuer) -> Key Vault Secrets User on the main vault
#   db_admin  the db-roles Job's ServiceAccount (AKS OIDC issuer) -> Key Vault Secrets User on the
#             db-admin vault only, which holds the Postgres administrator password (ADR 0022)
#   github    GitHub Actions on main (token.actions.githubusercontent.com) -> AcrPush (module.acr)

locals {
  # Fixed audience of Entra workload identity federation, for both issuers.
  token_exchange_audience = ["api://AzureADTokenExchange"]
}

resource "azurerm_user_assigned_identity" "workload" {
  name                = var.workload_identity_name
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

resource "azurerm_federated_identity_credential" "workload" {
  name                      = "aks-${replace(var.workload_subject, ":", "-")}"
  user_assigned_identity_id = azurerm_user_assigned_identity.workload.id
  issuer                    = var.aks_oidc_issuer_url
  subject                   = var.workload_subject
  audience                  = local.token_exchange_audience
}

resource "azurerm_user_assigned_identity" "db_admin" {
  name                = var.db_admin_identity_name
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

resource "azurerm_federated_identity_credential" "db_admin" {
  name                      = "aks-${replace(var.db_admin_subject, ":", "-")}"
  user_assigned_identity_id = azurerm_user_assigned_identity.db_admin.id
  issuer                    = var.aks_oidc_issuer_url
  subject                   = var.db_admin_subject
  audience                  = local.token_exchange_audience
}

resource "azurerm_user_assigned_identity" "github" {
  name                = var.github_identity_name
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

resource "azurerm_federated_identity_credential" "github_main" {
  name                      = "github-main"
  user_assigned_identity_id = azurerm_user_assigned_identity.github.id
  issuer                    = "https://token.actions.githubusercontent.com"
  subject                   = var.github_subject
  audience                  = local.token_exchange_audience
}
