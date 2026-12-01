# tflint for deploy/terraform (CI: .github/workflows/terraform.yml; locally: README.md).
config {
  # Inspect the local modules with the values the root passes to them.
  call_module_type = "local"
}

plugin "terraform" {
  enabled = true
  preset  = "all"
}

plugin "azurerm" {
  enabled = true
  version = "0.33.0"
  source  = "github.com/terraform-linters/tflint-ruleset-azurerm"
}

# Off: `terraform destroy` is the documented way to stop the demo's cost (README, Destroy), and
# prevent_destroy would block it. The Key Vault's data is protected by soft delete + purge protection
# instead (README, Known deviations).
rule "azurerm_resources_missing_prevent_destroy" {
  enabled = false
}
