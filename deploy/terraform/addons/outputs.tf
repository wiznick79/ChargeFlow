# No output is secret. The Argo CD admin password stays in the cluster (Secret
# argocd/argocd-initial-admin-secret, README "Argo CD access") and is never read by Terraform.

output "ingress_host" {
  description = "Public host of the chart's Ingress (values-azure.yaml ingress.host; azure-smoke.ps1 -Host)."
  value       = local.ingress_host
}

output "dns_label" {
  description = "DNS label set on the web application routing load balancer IP."
  value       = local.dns_label
}

output "acme_server" {
  description = "Let's Encrypt directory of the ClusterIssuer letsencrypt (staging or production)."
  value       = var.acme_server
}

output "argocd_namespace" {
  description = "Namespace of Argo CD."
  value       = local.argocd_namespace
}

output "argocd_port_forward" {
  description = "How to reach the Argo CD UI/API (not exposed publicly)."
  value       = "kubectl -n ${local.argocd_namespace} port-forward svc/argocd-server 8080:443, then https://localhost:8080"
}
