# Event Hubs Standard namespace used through its Kafka endpoint (<name>.servicebus.windows.net:9093,
# SASL_SSL, PLAIN, user $ConnectionString; ADR 0015). Standard has the Kafka endpoint enabled. One event
# hub per Kafka topic (var.event_hubs, from common Topics.java); Kafka consumer groups are created
# implicitly on first use, so there is no consumer-group resource. No public endpoint: a private
# endpoint in the private-endpoints subnet, resolved through privatelink.servicebus.windows.net.
# The listen/send connection string goes to Key Vault inside the JAAS line `kafka-jaas` and is never
# an output.

resource "azurerm_eventhub_namespace" "this" {
  #checkov:skip=CKV_AZURE_228:Zone redundancy is not a setting in azurerm 4.x (zone_redundant was removed; the 4.81.0 schema has no such argument): Azure makes new namespaces zone redundant itself in regions with availability zones.
  name                 = var.name
  location             = var.location
  resource_group_name  = var.resource_group_name
  sku                  = "Standard"
  capacity             = var.capacity
  auto_inflate_enabled = false # fixed cost; capacity is the lever
  # SAS must stay on: the Kafka clients authenticate with SASL PLAIN and a connection string (ADR 0015);
  # Entra OAuth for the Kafka clients is out of scope.
  local_authentication_enabled  = true
  minimum_tls_version           = "1.2"
  public_network_access_enabled = false
  tags                          = var.tags
}

resource "azurerm_eventhub" "this" {
  for_each = var.event_hubs

  name              = each.key
  namespace_id      = azurerm_eventhub_namespace.this.id
  partition_count   = each.value.partitions
  message_retention = var.message_retention_days
}

# Namespace-level rule: one connection string for every topic, as the services share one Kafka client
# configuration. Listen + send, no manage (topics are Terraform's job, SPRING_KAFKA_ADMIN_AUTO_CREATE=false).
resource "azurerm_eventhub_namespace_authorization_rule" "listen_send" {
  name                = "listen-send"
  namespace_name      = azurerm_eventhub_namespace.this.name
  resource_group_name = var.resource_group_name
  listen              = true
  send                = true
  manage              = false
}

resource "azurerm_private_endpoint" "this" {
  name                = "${var.name}-pe"
  location            = var.location
  resource_group_name = var.resource_group_name
  subnet_id           = var.private_endpoint_subnet_id
  tags                = var.tags

  private_service_connection {
    name                           = "${var.name}-psc"
    private_connection_resource_id = azurerm_eventhub_namespace.this.id
    subresource_names              = ["namespace"]
    is_manual_connection           = false
  }

  private_dns_zone_group {
    name                 = "eventhubs"
    private_dns_zone_ids = [var.private_dns_zone_id]
  }
}

resource "azurerm_key_vault_secret" "kafka_jaas" {
  #checkov:skip=CKV_AZURE_41:No expiration date: an expiry only means something with a rotation process behind it, and there is none to drive it in the demo; key rotation is an operator step (README).
  name = "kafka-jaas"
  # SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG of the services. `$ConnectionString` is literal (HCL only
  # interpolates `${`).
  value = format(
    "org.apache.kafka.common.security.plain.PlainLoginModule required username=\"$ConnectionString\" password=\"%s\";",
    azurerm_eventhub_namespace_authorization_rule.listen_send.primary_connection_string,
  )
  key_vault_id = var.key_vault_id
  content_type = "text/plain"
  tags         = var.tags
}
