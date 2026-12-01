terraform {
  # Validated with Terraform 1.17.2, azurerm 4.81.0 (same pin as the foundation root), helm 3.3.0 and
  # kubernetes 3.6.0 (see .terraform.lock.hcl).
  required_version = "~> 1.17"

  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.81"
    }
    helm = {
      source  = "hashicorp/helm"
      version = "~> 3.3"
    }
    kubernetes = {
      source  = "hashicorp/kubernetes"
      version = "~> 3.6"
    }
  }

  # Same storage account as the foundation root, its own key (README: chargeflow-addons.tfstate). Values
  # come from `terraform init -backend-config=...`; nothing about the backend is committed.
  backend "azurerm" {}
}

# Only reads the cluster (data source); subscription from ARM_SUBSCRIPTION_ID, credentials from az login.
provider "azurerm" {
  features {}
}

# The cluster's own credentials (local accounts, no Entra integration: ADR 0015, CKV_AZURE_141), read at
# plan time from the cluster the foundation root created. That is why this is a separate root: in the
# foundation root the cluster does not exist yet when the providers are configured.
locals {
  kube = data.azurerm_kubernetes_cluster.this.kube_config[0]
}

provider "kubernetes" {
  host                   = local.kube.host
  client_certificate     = base64decode(local.kube.client_certificate)
  client_key             = base64decode(local.kube.client_key)
  cluster_ca_certificate = base64decode(local.kube.cluster_ca_certificate)
}

provider "helm" {
  kubernetes = {
    host                   = local.kube.host
    client_certificate     = base64decode(local.kube.client_certificate)
    client_key             = base64decode(local.kube.client_key)
    cluster_ca_certificate = base64decode(local.kube.cluster_ca_certificate)
  }
}
