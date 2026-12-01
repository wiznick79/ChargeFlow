# Azure Managed Redis (resource azurerm_managed_redis, Microsoft.Cache/redisEnterprise; available in
# azurerm 4.81.0, no azapi fallback needed). TLS only on port 10000, access-key auth, no public endpoint:
# clients reach it through a private endpoint in the private-endpoints subnet, resolved by the
# privatelink.redis.azure.net zone of module.network. The primary access key goes to Key Vault as
# `redis-key` and is never an output.

locals {
  # Provider arguments for the persistence variable (only one method at a time).
  aof_frequency = var.persistence == "aof" ? "1s" : null
  rdb_frequency = var.persistence == "rdb" ? "1h" : null
}

resource "azurerm_managed_redis" "this" {
  name                      = var.name
  location                  = var.location
  resource_group_name       = var.resource_group_name
  sku_name                  = var.sku_name
  high_availability_enabled = var.high_availability_enabled
  public_network_access     = "Disabled"
  tags                      = var.tags

  default_database {
    # Spring Data Redis is configured as a standalone client (spring.data.redis.host/port), and
    # session-service's StationCredentialSync RENAMEs a temporary hash onto chargeflow:station-secrets:
    # with OSSCluster (provider default) a standalone client gets MOVED redirects, and with
    # EnterpriseCluster RENAME across hash slots fails with CROSSSLOT. NoCluster keeps every key on one
    # shard like the kind Redis; it requires a size of 25 GB or less, and changing it recreates the
    # database.
    clustering_policy                  = "NoCluster"
    client_protocol                    = "Encrypted" # TLS only (port 10000)
    access_keys_authentication_enabled = true        # SPRING_DATA_REDIS_PASSWORD = Key Vault redis-key
    # The keys are station state and counters, not a cache: never evict them under memory pressure.
    eviction_policy = "NoEviction"

    persistence_append_only_file_backup_frequency = local.aof_frequency
    persistence_redis_database_backup_frequency   = local.rdb_frequency
  }
}

resource "azurerm_private_endpoint" "this" {
  name                = "${var.name}-pe"
  location            = var.location
  resource_group_name = var.resource_group_name
  subnet_id           = var.private_endpoint_subnet_id
  tags                = var.tags

  private_service_connection {
    name                           = "${var.name}-psc"
    private_connection_resource_id = azurerm_managed_redis.this.id
    subresource_names              = ["redisEnterprise"]
    is_manual_connection           = false
  }

  private_dns_zone_group {
    name                 = "redis"
    private_dns_zone_ids = [var.private_dns_zone_id]
  }
}

resource "azurerm_key_vault_secret" "redis_key" {
  #checkov:skip=CKV_AZURE_41:No expiration date: an expiry only means something with a rotation process behind it, and there is none to drive it in the demo; key rotation is an operator step (README).
  name         = "redis-key"
  value        = azurerm_managed_redis.this.default_database[0].primary_access_key
  key_vault_id = var.key_vault_id
  content_type = "text/plain"
  tags         = var.tags
}
