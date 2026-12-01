output "vnet_id" {
  description = "VNet id."
  value       = azurerm_virtual_network.this.id
}

output "vnet_name" {
  description = "VNet name."
  value       = azurerm_virtual_network.this.name
}

output "aks_subnet_id" {
  description = "Subnet of the AKS nodes."
  value       = azurerm_subnet.aks.id
}

output "postgres_subnet_id" {
  description = "Subnet delegated to Microsoft.DBforPostgreSQL/flexibleServers."
  value       = azurerm_subnet.postgres.id
}

output "private_endpoints_subnet_id" {
  description = "Subnet for private endpoints."
  value       = azurerm_subnet.private_endpoints.id
}

output "private_dns_zone_ids" {
  description = "Private DNS zone ids by key (postgres, redis, eventhubs), each linked to the VNet."
  # Depends on the links so a consumer never registers records in a zone the VNet cannot resolve yet.
  value      = { for key, zone in azurerm_private_dns_zone.this : key => zone.id }
  depends_on = [azurerm_private_dns_zone_virtual_network_link.this]
}
