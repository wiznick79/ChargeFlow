# Non-secret only: the connection string is written to Key Vault (kafka-jaas) inside this module.

output "id" {
  description = "Namespace id."
  value       = azurerm_eventhub_namespace.this.id
}

output "namespace_name" {
  description = "Namespace name without domain (values-azure.yaml azure.eventHubsNamespace)."
  value       = azurerm_eventhub_namespace.this.name
}

output "event_hub_names" {
  description = "Event hubs (Kafka topics) created."
  value       = sort([for hub in azurerm_eventhub.this : hub.name])
}
