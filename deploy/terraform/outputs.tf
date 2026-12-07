# No output is secret (Global Constraints): names, ids, client ids and URLs only.

output "resource_group" {
  description = "Resource group of the cluster and its resources."
  value       = azurerm_resource_group.main.name
}

output "location" {
  description = "Azure region."
  value       = azurerm_resource_group.main.location
}

output "tenant_id" {
  description = "Entra tenant id (values-azure.yaml secrets.keyVault.tenantId; GitHub variable AZURE_TENANT_ID)."
  value       = data.azurerm_client_config.current.tenant_id
}

output "subscription_id" {
  description = "Subscription id (GitHub variable AZURE_SUBSCRIPTION_ID for azure/login)."
  value       = data.azurerm_client_config.current.subscription_id
}

output "name_suffix" {
  description = "Random suffix of the globally unique names; Task 9 reuses it."
  value       = local.suffix
}

output "aks_name" {
  description = "AKS cluster name (az aks get-credentials -g <resource_group> -n <aks_name>)."
  value       = module.aks.name
}

output "aks_oidc_issuer_url" {
  description = "OIDC issuer of the cluster (federated identity credentials)."
  value       = module.aks.oidc_issuer_url
}

output "acr_name" {
  description = "ACR name (az acr login -n <acr_name>)."
  value       = module.acr.name
}

output "acr_login_server" {
  description = "ACR login server (values-azure.yaml global.imageRegistry)."
  value       = module.acr.login_server
}

output "key_vault_name" {
  description = "Key Vault name (values-azure.yaml secrets.keyVault.name)."
  value       = module.keyvault.name
}

output "key_vault_id" {
  description = "Key Vault resource id; Task 9 writes the secrets into it."
  value       = module.keyvault.id
}

output "workload_identity_client_id" {
  description = "Client id of the services' identity, federated to ServiceAccount chargeflow/chargeflow (values-azure.yaml secrets.keyVault.clientId)."
  value       = module.identity.workload_client_id
}

output "db_admin_key_vault_name" {
  description = "Name of the db-admin Key Vault, readable only by the db-roles Job (values-azure.yaml db.serviceRoles.keyVault.name, ADR 0022)."
  value       = module.keyvault_db_admin.name
}

output "db_admin_identity_client_id" {
  description = "Client id of the identity federated to ServiceAccount chargeflow/chargeflow-db-admin (values-azure.yaml db.serviceRoles.keyVault.clientId)."
  value       = module.identity.db_admin_client_id
}

output "github_oidc_client_id" {
  description = "Client id of the identity GitHub Actions on main logs in as to push to ACR (GitHub variable AZURE_CLIENT_ID)."
  value       = module.identity.github_client_id
}

# Network interface for Task 9 (data services with private access only).
output "vnet_id" {
  description = "VNet id."
  value       = module.network.vnet_id
}

output "aks_subnet_id" {
  description = "Subnet of the AKS nodes."
  value       = module.network.aks_subnet_id
}

output "postgres_subnet_id" {
  description = "Subnet delegated to Microsoft.DBforPostgreSQL/flexibleServers (VNet integration)."
  value       = module.network.postgres_subnet_id
}

output "private_endpoints_subnet_id" {
  description = "Subnet for the private endpoints of Managed Redis and Event Hubs."
  value       = module.network.private_endpoints_subnet_id
}

output "private_dns_zone_ids" {
  description = "Private DNS zones linked to the VNet, by key: postgres (VNet-integrated flexible server), redis (Managed Redis private endpoint), eventhubs (Event Hubs private endpoint)."
  value       = module.network.private_dns_zone_ids
}

# Data services (Task 9). Host names only: the passwords, access key and connection string are written
# to Key Vault (db-password and its role copies to the db-admin vault; db-password-<role>, redis-key,
# kafka-jaas to the main vault) inside the modules and are never outputs.
output "postgres_fqdn" {
  description = "PostgreSQL Flexible Server FQDN, private DNS only (values-azure.yaml azure.postgresHost)."
  value       = module.postgres.fqdn
}

output "redis_host" {
  description = "Azure Managed Redis host name, TLS port 10000, private endpoint (values-azure.yaml azure.redisHost)."
  value       = module.redis.hostname
}

output "eventhubs_namespace" {
  description = "Event Hubs namespace name without domain; Kafka endpoint <name>.servicebus.windows.net:9093 (values-azure.yaml azure.eventHubsNamespace)."
  value       = module.eventhubs.namespace_name
}
