# Key Vault in RBAC mode (no access policies). Secrets Officer for whoever runs Terraform (writes the
# secrets), Secrets User for the identities the CSI driver reads them as. Used twice by the root: the main
# vault (services' identity) and the db-admin vault (db-roles Job's identity, ADR 0022).

resource "azurerm_key_vault" "this" {
  #checkov:skip=CKV_AZURE_189:Public network access stays on: the operator writes secrets from outside the VNet; every request still needs an Entra token and an RBAC role. A private endpoint plus firewall is a follow-up.
  #checkov:skip=CKV_AZURE_109:No network ACL default-deny for the same reason (operator IP not known to the repository; the cluster reaches the vault through its public outbound IP).
  #checkov:skip=CKV2_AZURE_32:No private endpoint for the vault (see CKV_AZURE_189).
  name                          = var.name
  location                      = var.location
  resource_group_name           = var.resource_group_name
  tenant_id                     = var.tenant_id
  sku_name                      = "standard"
  rbac_authorization_enabled    = true
  soft_delete_retention_days    = var.soft_delete_retention_days
  purge_protection_enabled      = var.purge_protection_enabled
  public_network_access_enabled = true
  tags                          = var.tags
}

resource "azurerm_role_assignment" "secrets_officer" {
  for_each = var.secrets_officer_principal_ids

  scope                = azurerm_key_vault.this.id
  role_definition_name = "Key Vault Secrets Officer"
  principal_id         = each.value
  # principal_type left to Azure: the caller may be a user (az login) or a service principal.
}

resource "azurerm_role_assignment" "secrets_user" {
  for_each = var.secrets_user_principal_ids

  scope                = azurerm_key_vault.this.id
  role_definition_name = "Key Vault Secrets User"
  principal_id         = each.value
  principal_type       = "ServicePrincipal"
}
