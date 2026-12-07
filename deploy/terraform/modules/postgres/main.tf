# PostgreSQL 16 Flexible Server with private access only: VNet-integrated in the delegated subnet,
# resolved through the private DNS zone of module.network, no public endpoint and no firewall rule.
# One database `chargeflow` with the schemas session, billing, ocpi and anomaly. The services do not log
# in as the administrator: each has its own role (ADR 0021), created in-cluster by the chart's db-roles
# Job, because the server is reachable only from the VNet. Terraform generates the passwords (ADR 0022):
#   - the administrator's goes to the db-admin vault as `db-password`, readable only by that Job;
#   - each role's goes to the main vault as `db-password-<role>` (its service reads it) and, as a copy
#     under the same name, to the db-admin vault (the Job sets it in Postgres). Both copies come from
#     the same random_password, so one apply changes both.
# None is an output; all are in the Terraform state (plan decision 4: state storage is private to Entra
# principals).

resource "random_password" "admin" {
  # Changing keepers replaces the password. "db-admin-vault" rotated it once when ADR 0022 moved it out of
  # the main vault, where every service pod could read it; the server's administrator_password follows
  # in the same apply, and only the db-roles Job and the operator's psql pod use it.
  keepers = {
    vault = "db-admin-vault"
  }

  length           = 32
  special          = true
  override_special = "-_.~" # safe in JDBC properties and shells; Azure needs 3 of 4 character classes
  min_lower        = 1
  min_upper        = 1
  min_numeric      = 1
  min_special      = 1
}

resource "azurerm_postgresql_flexible_server" "this" {
  #checkov:skip=CKV2_AZURE_57:Private access through VNet integration (delegated subnet + private DNS zone, public access off) instead of a private endpoint: the two are alternative private modes of a flexible server, and a VNet-integrated server cannot have a private endpoint.
  #checkov:skip=CKV_AZURE_136:No geo-redundant backup: a second region's backup storage for a demo database; local backups with point-in-time restore (backup_retention_days) remain.
  name                = var.name
  location            = var.location
  resource_group_name = var.resource_group_name
  version             = "16"
  sku_name            = var.sku_name
  storage_mb          = var.storage_mb
  auto_grow_enabled   = true # a full disk makes the server read-only; growing is cheaper than an outage
  tags                = var.tags

  # The chart's db.user (values.yaml): the login of the db-roles Job. Fixed on purpose, changing it
  # here without the chart would stop the Job from creating and updating the service roles.
  administrator_login    = "chargeflow"
  administrator_password = random_password.admin.result

  backup_retention_days        = var.backup_retention_days
  geo_redundant_backup_enabled = false

  # Private access (VNet integration): no public endpoint at all.
  delegated_subnet_id           = var.delegated_subnet_id
  private_dns_zone_id           = var.private_dns_zone_id
  public_network_access_enabled = false

  authentication {
    password_auth_enabled         = true
    active_directory_auth_enabled = false # Entra auth for the database is out of scope (plan decision 2)
  }

  lifecycle {
    # `zone` is left unset so Azure picks an availability zone with Burstable capacity; it is stored
    # after creation and must not cause a replacement if Azure ever moves the server (maintenance).
    ignore_changes = [zone]
  }
}

resource "azurerm_postgresql_flexible_server_database" "chargeflow" {
  name      = "chargeflow"
  server_id = azurerm_postgresql_flexible_server.this.id
  charset   = "UTF8"
  collation = "en_US.utf8"
}

resource "azurerm_key_vault_secret" "db_password" {
  #checkov:skip=CKV_AZURE_41:No expiration date: an expiry only means something with a rotation process behind it, and there is none to drive it in the demo; rotation is an operator step (README).
  name         = "db-password"
  value        = random_password.admin.result
  key_vault_id = var.admin_key_vault_id
  content_type = "text/plain"
  tags         = var.tags
}

# One password per service role (chart: services.<name>.dbRole, Key Vault db-password-<role>). The
# db-roles Job sets them on every sync, so a new value here reaches Postgres at the next sync.
resource "random_password" "role" {
  for_each = var.service_roles

  length           = 32
  special          = true
  override_special = "-_.~"
}

resource "azurerm_key_vault_secret" "role_password" {
  #checkov:skip=CKV_AZURE_41:No expiration date, as db-password: rotation is an operator step (README).
  for_each = var.service_roles

  name         = "db-password-${each.key}"
  value        = random_password.role[each.key].result
  key_vault_id = var.key_vault_id
  content_type = "text/plain"
  tags         = var.tags
}

# The db-roles Job's copy of each role password, in the db-admin vault next to db-password, so the Job
# mounts one vault as one identity and needs no role on the main vault.
resource "azurerm_key_vault_secret" "admin_role_password" {
  #checkov:skip=CKV_AZURE_41:No expiration date, as db-password: rotation is an operator step (README).
  for_each = var.service_roles

  name         = "db-password-${each.key}"
  value        = random_password.role[each.key].result
  key_vault_id = var.admin_key_vault_id
  content_type = "text/plain"
  tags         = var.tags
}
