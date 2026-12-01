output "id" {
  description = "Vault id."
  value       = azurerm_key_vault.this.id
  # Callers that write secrets need the officer role to exist first.
  depends_on = [azurerm_role_assignment.secrets_officer]
}

output "name" {
  description = "Vault name."
  value       = azurerm_key_vault.this.name
}

output "uri" {
  description = "Vault URI, https://<name>.vault.azure.net/."
  value       = azurerm_key_vault.this.vault_uri
}
