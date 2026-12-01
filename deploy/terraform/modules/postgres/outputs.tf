# Non-secret only: the password is written to Key Vault (db-password) inside this module.

output "id" {
  description = "Server id."
  value       = azurerm_postgresql_flexible_server.this.id
}

output "fqdn" {
  description = "Server FQDN, resolvable inside the VNet only (values-azure.yaml azure.postgresHost)."
  value       = azurerm_postgresql_flexible_server.this.fqdn
}

output "database_name" {
  description = "Application database."
  value       = azurerm_postgresql_flexible_server_database.chargeflow.name
}

output "administrator_login" {
  description = "Administrator login (chart db.user)."
  value       = azurerm_postgresql_flexible_server.this.administrator_login
}
