# Second Terraform root (ADR 0016), applied after deploy/terraform: Argo CD, its root Application and
# the DNS label of the ingress IP. Everything else on the cluster (cert-manager, the ClusterIssuer, the
# ChargeFlow chart) is synced by Argo CD from deploy/argocd.
#
# The per-environment values of the chart are read from the foundation's state outputs (non-secret,
# deploy/terraform/outputs.tf) and handed to the root Application as Helm values, so they never pass
# through git or a hand-copied file.

data "terraform_remote_state" "foundation" {
  backend = "azurerm"
  config = {
    storage_account_name = var.state_storage_account_name
    container_name       = var.state_container_name
    key                  = var.foundation_state_key
    use_azuread_auth     = true
  }
}

data "azurerm_kubernetes_cluster" "this" {
  name                = data.terraform_remote_state.foundation.outputs.aks_name
  resource_group_name = data.terraform_remote_state.foundation.outputs.resource_group
}

locals {
  foundation = data.terraform_remote_state.foundation.outputs

  dns_label    = coalesce(var.dns_label, "chargeflow-${local.foundation.name_suffix}")
  ingress_host = "${local.dns_label}.${local.foundation.location}.cloudapp.azure.com"

  # deploy/argocd/apps/values.yaml: environment.* become the chargeflow Application's ten
  # helm.parameters (values-azure.yaml header), acme.* the ClusterIssuer's account.
  root_values = {
    environment = {
      imageRegistry = local.foundation.acr_login_server
      ingressHost   = local.ingress_host
      keyVault = {
        name     = local.foundation.key_vault_name
        tenantId = local.foundation.tenant_id
        clientId = local.foundation.workload_identity_client_id
      }
      # The db-roles Job's own vault and identity (ADR 0022).
      dbAdmin = {
        keyVaultName = local.foundation.db_admin_key_vault_name
        clientId     = local.foundation.db_admin_identity_client_id
      }
      postgresHost       = local.foundation.postgres_fqdn
      redisHost          = local.foundation.redis_host
      eventHubsNamespace = local.foundation.eventhubs_namespace
    }
    acme = {
      email  = var.acme_email
      server = var.acme_server
    }
  }

  # The root Application as committed (no environment values), plus the values above.
  root_app = yamldecode(file("${path.module}/../../argocd/root-app.yaml"))

  argocd_namespace = "argocd"

  # Argo CD 1.8 dropped the health check of argoproj.io/Application; without it the root app's sync
  # waves would not wait for cert-manager to be Healthy before the ClusterIssuer (Argo CD docs,
  # "Resource Health", app-of-apps with sync waves).
  application_health_lua = <<-EOT
    hs = {}
    hs.status = "Progressing"
    hs.message = ""
    if obj.status ~= nil then
      if obj.status.health ~= nil then
        hs.status = obj.status.health.status
        if obj.status.health.message ~= nil then
          hs.message = obj.status.health.message
        end
      end
    end
    return hs
  EOT
}

# ---- DNS label of the ingress IP ----------------------------------------------------------------
# The web application routing add-on creates the NginxIngressController `default` (ingress class
# webapprouting.kubernetes.azure.com) with a public load balancer. With the add-on's default mode
# AnnotationControlled its loadBalancerAnnotations may be edited (Microsoft Learn, "Configure ... the
# application routing add-on"), so the label is set there and Azure publishes
# <dns_label>.<location>.cloudapp.azure.com for the IP. The object exists once the cluster does, so it is
# imported (not created) and only the fields below are applied (server-side apply).
import {
  to = kubernetes_manifest.default_ingress_controller
  id = "apiVersion=approuting.kubernetes.azure.com/v1alpha1,kind=NginxIngressController,name=default"
}

resource "kubernetes_manifest" "default_ingress_controller" {
  manifest = {
    apiVersion = "approuting.kubernetes.azure.com/v1alpha1"
    kind       = "NginxIngressController"
    metadata = {
      name = "default"
    }
    spec = {
      # The add-on's values for the default controller, unchanged (both required by the CRD).
      ingressClassName     = "webapprouting.kubernetes.azure.com"
      controllerNamePrefix = "nginx"
      loadBalancerAnnotations = {
        "service.beta.kubernetes.io/azure-dns-label-name" = local.dns_label
      }
    }
  }

  field_manager {
    name            = "terraform-addons"
    force_conflicts = true
  }
}

# ---- Argo CD ------------------------------------------------------------------------------------
resource "helm_release" "argocd" {
  name             = "argocd"
  repository       = "https://argoproj.github.io/argo-helm"
  chart            = "argo-cd"
  version          = var.argocd_chart_version
  namespace        = local.argocd_namespace
  create_namespace = true
  wait             = true
  timeout          = 600

  values = [yamlencode({
    # Objects named argocd-server, argocd-repo-server, ... (the names the runbook uses).
    fullnameOverride = "argocd"
    configs = {
      cm = {
        "resource.customizations.health.argoproj.io_Application" = local.application_health_lua
      }
      # server.insecure stays false (chart default): the API server keeps its own TLS, reached only
      # through `kubectl port-forward` (no Ingress, Service type ClusterIP). RBAC: chart default
      # (policy.default empty; only the local admin user).
    }
    server = {
      service = {
        type = "ClusterIP"
      }
    }
    # No SSO and no notification receivers in this demo: fewer pods on the two nodes.
    dex = {
      enabled = false
    }
    notifications = {
      enabled = false
    }
  })]
}

# The root Application needs the Application CRD that helm_release.argocd installs. A
# kubernetes_manifest here would need the CRD at plan time and fail the first plan on a fresh cluster;
# a second helm_release (the official argocd-apps chart) is only rendered and applied at apply time,
# after Argo CD is up.
resource "helm_release" "root_app" {
  name       = "argocd-apps"
  repository = "https://argoproj.github.io/argo-helm"
  chart      = "argocd-apps"
  version    = var.argocd_apps_chart_version
  namespace  = local.argocd_namespace

  values = [yamlencode({
    applications = {
      (local.root_app.metadata.name) = {
        namespace   = local.root_app.metadata.namespace
        project     = local.root_app.spec.project
        source      = merge(local.root_app.spec.source, { helm = { valuesObject = local.root_values } })
        destination = local.root_app.spec.destination
        syncPolicy  = local.root_app.spec.syncPolicy
      }
    }
  })]

  depends_on = [helm_release.argocd]
}
