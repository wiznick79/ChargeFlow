# Data services (Task 9), private access only (scripts/terraform-policy-check.ps1 guards the modules):
#   postgres   Flexible Server 16 in the delegated subnet          -> main vault db-password-<role> x5;
#                                                                     db-admin vault db-password and the five copies
#   redis      Azure Managed Redis behind a private endpoint       -> Key Vault redis-key
#   eventhubs  Event Hubs Standard (Kafka) behind a private endpoint -> Key Vault kafka-jaas
# The three token hashes (api-token-sha256, ocpi-token-sha256, demo-token-sha256) are NOT written here:
# they would have to pass through Terraform variables and state. The operator sets them with
# `az keyvault secret set` (README, "Operator secrets").

locals {
  # Kafka topics = event hubs: every topic of common/.../Topics.java and the `.dlt` topic of each
  # consumed topic, with the partition counts of the services' NewTopic beans and the infra chart's
  # topic-init Job (6 for the three main topics: the listeners run with concurrency 3; 1 per DLT).
  # Retention 7 days everywhere, the Standard maximum at no extra cost: a consumer outage of more than a
  # day (a weekend) must not lose events, and a dead letter must survive until someone looks at it.
  event_hubs = {
    "ocpp.station-events"     = { partitions = 6, retention_days = 7 }
    "ocpp.station-events.dlt" = { partitions = 1, retention_days = 7 }
    "session.completed"       = { partitions = 6, retention_days = 7 }
    "session.completed.dlt"   = { partitions = 1, retention_days = 7 }
    "billing.cdr-created"     = { partitions = 6, retention_days = 7 }
    "billing.cdr-created.dlt" = { partitions = 1, retention_days = 7 }
  }
}

# Azure RBAC is eventually consistent: a secret write right after `Key Vault Secrets Officer` was
# assigned can fail with 403 for several minutes. Every azurerm_key_vault_secret takes the vault id from
# this resource's triggers, so the writes start 120 s after the role assignment (module.keyvault.id
# depends on it) and the first apply does not have to be re-run.
resource "time_sleep" "key_vault_rbac" {
  create_duration = "120s"

  triggers = {
    key_vault_id = module.keyvault.id
  }
}

# The same wait for the db-admin vault. A resource of its own, not a second trigger above: changing the
# triggers would replace time_sleep.key_vault_rbac, and the secrets above take their vault id from it.
resource "time_sleep" "db_admin_key_vault_rbac" {
  create_duration = "120s"

  triggers = {
    key_vault_id = module.keyvault_db_admin.id
  }
}

module "postgres" {
  source = "./modules/postgres"

  name                  = "${var.name_prefix}-pg-${local.suffix}"
  location              = var.location
  resource_group_name   = azurerm_resource_group.main.name
  delegated_subnet_id   = module.network.postgres_subnet_id
  private_dns_zone_id   = module.network.private_dns_zone_ids["postgres"]
  sku_name              = var.postgres_sku_name
  storage_mb            = var.postgres_storage_mb
  backup_retention_days = var.postgres_backup_retention_days
  key_vault_id          = time_sleep.key_vault_rbac.triggers["key_vault_id"]
  admin_key_vault_id    = time_sleep.db_admin_key_vault_rbac.triggers["key_vault_id"]
  tags                  = local.tags
}

module "redis" {
  source = "./modules/redis"

  name                       = "${var.name_prefix}-redis-${local.suffix}"
  location                   = var.location
  resource_group_name        = azurerm_resource_group.main.name
  sku_name                   = var.redis_sku_name
  high_availability_enabled  = var.redis_high_availability_enabled
  persistence                = var.redis_persistence
  private_endpoint_subnet_id = module.network.private_endpoints_subnet_id
  private_dns_zone_id        = module.network.private_dns_zone_ids["redis"]
  key_vault_id               = time_sleep.key_vault_rbac.triggers["key_vault_id"]
  tags                       = local.tags
}

module "eventhubs" {
  source = "./modules/eventhubs"

  name                       = "${var.name_prefix}-eh-${local.suffix}"
  location                   = var.location
  resource_group_name        = azurerm_resource_group.main.name
  capacity                   = var.eventhubs_capacity
  event_hubs                 = local.event_hubs
  private_endpoint_subnet_id = module.network.private_endpoints_subnet_id
  private_dns_zone_id        = module.network.private_dns_zone_ids["eventhubs"]
  key_vault_id               = time_sleep.key_vault_rbac.triggers["key_vault_id"]
  tags                       = local.tags
}
