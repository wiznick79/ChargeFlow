terraform {
  # Validated with Terraform 1.17.2 and azurerm 4.81.0 / random 3.9.1 / time 0.14.2 (see
  # .terraform.lock.hcl).
  required_version = "~> 1.17"

  required_providers {
    azurerm = {
      source  = "hashicorp/azurerm"
      version = "~> 4.81"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.9"
    }
    time = {
      source  = "hashicorp/time"
      version = "~> 0.14"
    }
  }

  # State lives in the storage account created by scripts/azure-bootstrap.ps1. All values come from
  # `terraform init -backend-config=...` flags that the script prints; nothing about the backend is
  # committed. CI runs `terraform init -backend=false` and never touches it.
  backend "azurerm" {}
}

provider "azurerm" {
  # Subscription from ARM_SUBSCRIPTION_ID (plan decision 1); credentials from `az login` locally.
  features {
    key_vault {
      # Never purge on destroy: with purge protection the vault stays soft-deleted (README, "Destroy").
      purge_soft_delete_on_destroy    = false
      recover_soft_deleted_key_vaults = true
    }
    resource_group {
      prevent_deletion_if_contains_resources = true
    }
  }
}
