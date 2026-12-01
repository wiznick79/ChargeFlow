# ACR Basic. No admin user: the cluster pulls with its kubelet identity (AcrPull), CI pushes with the
# GitHub OIDC identity (AcrPush). Role assignments are keyed by a static name so for_each never
# depends on values only known after apply.

resource "azurerm_container_registry" "this" {
  #checkov:skip=CKV_AZURE_139:Public network access stays on: Basic has no private endpoints or firewall (Premium only); access is Entra RBAC only, admin user disabled.
  #checkov:skip=CKV_AZURE_163:No Defender for Containers vulnerability scanning (per-image cost); CI already builds from pinned base images (ADR 0006).
  #checkov:skip=CKV_AZURE_164:Content trust (signed images) needs Premium; Basic chosen for cost (plan decision 2).
  #checkov:skip=CKV_AZURE_165:Geo-replication needs Premium; one region is enough for the demo.
  #checkov:skip=CKV_AZURE_166:Quarantine policy needs Premium.
  #checkov:skip=CKV_AZURE_167:Untagged-manifest retention policy needs Premium.
  #checkov:skip=CKV_AZURE_233:Zone redundancy needs Premium.
  #checkov:skip=CKV_AZURE_237:Dedicated data endpoints need Premium.
  name                = var.name
  location            = var.location
  resource_group_name = var.resource_group_name
  sku                 = "Basic"
  admin_enabled       = false
  tags                = var.tags
}

resource "azurerm_role_assignment" "pull" {
  for_each = var.pull_principal_ids

  scope                = azurerm_container_registry.this.id
  role_definition_name = "AcrPull"
  principal_id         = each.value
  principal_type       = "ServicePrincipal"
}

resource "azurerm_role_assignment" "push" {
  for_each = var.push_principal_ids

  scope                = azurerm_container_registry.this.id
  role_definition_name = "AcrPush"
  principal_id         = each.value
  principal_type       = "ServicePrincipal"
}
