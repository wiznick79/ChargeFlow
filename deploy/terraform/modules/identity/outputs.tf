output "workload_client_id" {
  description = "Client id of the workload identity (ServiceAccount annotation azure.workload.identity/client-id)."
  value       = azurerm_user_assigned_identity.workload.client_id
}

output "workload_principal_id" {
  description = "Principal (object) id of the workload identity, for role assignments."
  value       = azurerm_user_assigned_identity.workload.principal_id
}

output "github_client_id" {
  description = "Client id of the GitHub OIDC identity (azure/login client-id)."
  value       = azurerm_user_assigned_identity.github.client_id
}

output "github_principal_id" {
  description = "Principal (object) id of the GitHub OIDC identity, for role assignments."
  value       = azurerm_user_assigned_identity.github.principal_id
}
