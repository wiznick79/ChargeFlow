# Non-secret only: the passwords are written to Key Vault (db-password, db-password-<role>, ADR 0022) inside this module.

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
  description = "Administrator login (chart db.user, used only by the db-roles Job)."
  value       = azurerm_postgresql_flexible_server.this.administrator_login
}
