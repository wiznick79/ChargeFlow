# One VNet, three subnets:
#   aks                nodes of the cluster (pods use the overlay pod CIDR, not VNet addresses)
#   postgres           delegated to Microsoft.DBforPostgreSQL/flexibleServers (Task 9, private access)
#   private-endpoints  private endpoints of Managed Redis and Event Hubs (Task 9)
# and the private DNS zones those services resolve through, linked to the VNet, so Task 9 only adds
# the servers and their private endpoints.

locals {
  # /16 -> aks /22 (1019 node addresses), postgres /24, private-endpoints /24.
  aks_prefix               = cidrsubnet(var.address_space, 6, 0)
  postgres_prefix          = cidrsubnet(var.address_space, 8, 4)
  private_endpoints_prefix = cidrsubnet(var.address_space, 8, 5)

  # Zone names from Microsoft's "Azure Private Endpoint private DNS zone values" (Managed Redis,
  # Event Hubs) and the flexible server private-access rule "must end with .postgres.database.azure.com"
  # (a name of the form <name1>.<name2>.postgres.database.azure.com cannot clash with a server name).
  private_dns_zones = {
    postgres  = "${var.name_prefix}.private.postgres.database.azure.com"
    redis     = "privatelink.redis.azure.net"
    eventhubs = "privatelink.servicebus.windows.net"
  }
}

resource "azurerm_virtual_network" "this" {
  name                = "${var.name_prefix}-vnet"
  location            = var.location
  resource_group_name = var.resource_group_name
  address_space       = [var.address_space]
  tags                = var.tags
}

resource "azurerm_subnet" "aks" {
  name                 = "aks"
  resource_group_name  = var.resource_group_name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [local.aks_prefix]
}

resource "azurerm_subnet" "postgres" {
  name                 = "postgres"
  resource_group_name  = var.resource_group_name
  virtual_network_name = azurerm_virtual_network.this.name
  address_prefixes     = [local.postgres_prefix]
  # The service adds this endpoint itself when the first server is created (WAL upload to Storage);
  # declaring it avoids a perpetual diff after Task 9.
  service_endpoints = ["Microsoft.Storage"]

  delegation {
    name = "postgres-flexible"
    service_delegation {
      name    = "Microsoft.DBforPostgreSQL/flexibleServers"
      actions = ["Microsoft.Network/virtualNetworks/subnets/join/action"]
    }
  }
}

resource "azurerm_subnet" "private_endpoints" {
  name                              = "private-endpoints"
  resource_group_name               = var.resource_group_name
  virtual_network_name              = azurerm_virtual_network.this.name
  address_prefixes                  = [local.private_endpoints_prefix]
  private_endpoint_network_policies = "Enabled" # the subnet NSG applies to the private endpoints too
}

# NSGs. The Azure defaults already allow VNet-internal traffic and the load balancer probes and deny
# everything else inbound; only the ingress ports are opened explicitly.

resource "azurerm_network_security_group" "aks" {
  name                = "${var.name_prefix}-aks-nsg"
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

# The web application routing add-on's public load balancer keeps the client source address and the
# frontend IP as destination (floating IP), so the rule matches any destination. Port 80 is needed for
# the Let's Encrypt HTTP-01 challenge (and the HTTPS redirect), 443 for the four public hosts. Nothing
# else of the cluster is reachable from the internet through the VNet.
resource "azurerm_network_security_rule" "aks_ingress_http" {
  #checkov:skip=CKV_AZURE_160:Port 80 must be open for the Let's Encrypt HTTP-01 challenge (plan decision 5); NGINX redirects plain HTTP to HTTPS.
  name                        = "allow-internet-http-https"
  network_security_group_name = azurerm_network_security_group.aks.name
  resource_group_name         = var.resource_group_name
  priority                    = 100
  direction                   = "Inbound"
  access                      = "Allow"
  protocol                    = "Tcp"
  source_address_prefix       = "Internet"
  source_port_range           = "*"
  destination_address_prefix  = "*"
  destination_port_ranges     = ["80", "443"]
}

resource "azurerm_subnet_network_security_group_association" "aks" {
  subnet_id                 = azurerm_subnet.aks.id
  network_security_group_id = azurerm_network_security_group.aks.id
}

resource "azurerm_network_security_group" "postgres" {
  name                = "${var.name_prefix}-postgres-nsg"
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

resource "azurerm_subnet_network_security_group_association" "postgres" {
  subnet_id                 = azurerm_subnet.postgres.id
  network_security_group_id = azurerm_network_security_group.postgres.id
}

resource "azurerm_network_security_group" "private_endpoints" {
  name                = "${var.name_prefix}-pe-nsg"
  location            = var.location
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

resource "azurerm_subnet_network_security_group_association" "private_endpoints" {
  subnet_id                 = azurerm_subnet.private_endpoints.id
  network_security_group_id = azurerm_network_security_group.private_endpoints.id
}

resource "azurerm_private_dns_zone" "this" {
  for_each = local.private_dns_zones

  name                = each.value
  resource_group_name = var.resource_group_name
  tags                = var.tags
}

resource "azurerm_private_dns_zone_virtual_network_link" "this" {
  for_each = local.private_dns_zones

  name                  = "${var.name_prefix}-${each.key}"
  resource_group_name   = var.resource_group_name
  private_dns_zone_name = azurerm_private_dns_zone.this[each.key].name
  virtual_network_id    = azurerm_virtual_network.this.id
  registration_enabled  = false
  tags                  = var.tags
}
