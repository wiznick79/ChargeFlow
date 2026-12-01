# Non-secret only: the access key is written to Key Vault (redis-key) inside this module.

output "id" {
  description = "Managed Redis id."
  value       = azurerm_managed_redis.this.id
}

output "hostname" {
  description = "Host name, resolved to the private endpoint inside the VNet (values-azure.yaml azure.redisHost)."
  value       = azurerm_managed_redis.this.hostname
}

output "port" {
  description = "TLS port of the default database (10000)."
  value       = azurerm_managed_redis.this.default_database[0].port
}
