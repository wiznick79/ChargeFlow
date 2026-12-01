# AKS, free control-plane tier, one system node pool on the VNet's aks subnet.
# Add-ons: OIDC issuer + workload identity (the chart's ServiceAccount reads Key Vault), the Key
# Vault secrets provider (Secrets Store CSI driver) and web application routing (managed NGINX,
# ingress class webapprouting.kubernetes.azure.com). Networking: Azure CNI overlay powered by Cilium,
# so pods take addresses from pod_cidr and not from the subnet.

resource "azurerm_kubernetes_cluster" "this" {
  #checkov:skip=CKV_AZURE_170:Free control-plane tier on purpose (plan decision 2): no uptime SLA, demo cost.
  #checkov:skip=CKV_AZURE_115:Public API server (no private cluster): the operator, CI and Argo CD bootstrap reach it from outside the VNet without a VPN or jump host; restrict with var.aks_authorized_ip_ranges.
  #checkov:skip=CKV_AZURE_6:Authorized IP ranges are optional (var.aks_authorized_ip_ranges, empty by default) because the operator's address is not known to the repository.
  #checkov:skip=CKV_AZURE_141:Local accounts stay enabled: kubectl and the addons root use the cluster's own credentials; Entra-only access would require kubelogin everywhere.
  #checkov:skip=CKV_AZURE_117:Platform-managed disk encryption; a customer-managed disk encryption set (key, vault access, rotation) is out of scope for the demo.
  #checkov:skip=CKV_AZURE_116:Azure Policy add-on not installed: its Gatekeeper pods take capacity on the two small nodes; the chart already enforces non-root, read-only root fs and no capabilities.
  #checkov:skip=CKV_AZURE_4:No Container Insights / Log Analytics (ingestion cost); metrics and logs come from the in-cluster Prometheus and Grafana stack (ADR 0007).
  #checkov:skip=CKV_AZURE_232:Single system pool runs the workloads too: a separate user pool would mean a third VM.
  #checkov:skip=CKV_AZURE_226:Managed OS disks: Standard_D2s_v5 has no local cache or temp disk to hold an ephemeral OS disk.
  #checkov:skip=CKV_AZURE_227:No encryption at host: it needs the subscription feature Microsoft.Compute/EncryptionAtHost registered first (subscription setting, outside this root); disks are still encrypted at rest with platform keys.
  name                = var.name
  location            = var.location
  resource_group_name = var.resource_group_name
  dns_prefix          = var.name
  kubernetes_version  = var.kubernetes_version
  sku_tier            = "Free"
  tags                = var.tags

  automatic_upgrade_channel         = "patch"
  node_os_upgrade_channel           = "NodeImage"
  role_based_access_control_enabled = true
  oidc_issuer_enabled               = true
  workload_identity_enabled         = true

  default_node_pool {
    name                        = "system"
    vm_size                     = var.node_vm_size
    node_count                  = var.node_count
    vnet_subnet_id              = var.subnet_id
    max_pods                    = 110
    os_sku                      = "AzureLinux"
    temporary_name_for_rotation = "systemtmp"
    tags                        = var.tags

    upgrade_settings {
      max_surge = "1"
    }
  }

  identity {
    type = "SystemAssigned"
  }

  network_profile {
    network_plugin      = "azure"
    network_plugin_mode = "overlay"
    network_data_plane  = "cilium"
    network_policy      = "cilium"
    load_balancer_sku   = "standard"
    outbound_type       = "loadBalancer"
    # Outside the VNet (10.40.0.0/16 by default) and outside each other.
    pod_cidr       = var.pod_cidr
    service_cidr   = var.service_cidr
    dns_service_ip = cidrhost(var.service_cidr, 10)
  }

  dynamic "api_server_access_profile" {
    for_each = length(var.authorized_ip_ranges) > 0 ? [1] : []
    content {
      authorized_ip_ranges = var.authorized_ip_ranges
    }
  }

  key_vault_secrets_provider {
    secret_rotation_enabled  = true
    secret_rotation_interval = "2m"
  }

  web_app_routing {
    # No Azure DNS zone: the public name is the <label>.<region>.cloudapp.azure.com of the ingress IP.
    dns_zone_ids = []
  }
}

# The cluster identity manages the load balancer and node NICs on a subnet outside its node resource
# group (bring-your-own VNet), so it needs Network Contributor there.
resource "azurerm_role_assignment" "cluster_network" {
  scope                = var.subnet_id
  role_definition_name = "Network Contributor"
  principal_id         = azurerm_kubernetes_cluster.this.identity[0].principal_id
  principal_type       = "ServicePrincipal"
}
