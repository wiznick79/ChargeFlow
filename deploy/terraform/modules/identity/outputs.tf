output "workload_client_id" {
  description = "Client id of the workload identity (ServiceAccount annotation azure.workload.identity/client-id)."
  value       = azurerm_user_assigned_identity.workload.client_id
}

output "workload_principal_id" {
  description = "Principal (object) id of the workload identity, for role assignments."
  value       = azurerm_user_assigned_identity.workload.principal_id
}

output "db_admin_client_id" {
  description = "Client id of the db-roles Job's identity (ServiceAccount annotation azure.workload.identity/client-id)."
  value       = azurerm_user_assigned_identity.db_admin.client_id
}

output "db_admin_principal_id" {
  description = "Principal (object) id of the db-roles Job's identity, for role assignments."
  value       = azurerm_user_assigned_identity.db_admin.principal_id
}

output "github_client_id" {
  description = "Client id of the GitHub OIDC identity (azure/login client-id)."
  value       = azurerm_user_assigned_identity.github.client_id
}

output "github_principal_id" {
  description = "Principal (object) id of the GitHub OIDC identity, for role assignments."
  value       = azurerm_user_assigned_identity.github.principal_id
}
