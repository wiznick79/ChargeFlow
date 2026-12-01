variable "name" {
  description = "Cluster name, also the DNS prefix."
  type        = string
}

variable "location" {
  description = "Azure region."
  type        = string
}

variable "resource_group_name" {
  description = "Resource group."
  type        = string
}

variable "subnet_id" {
  description = "Subnet of the nodes."
  type        = string
}

variable "node_vm_size" {
  description = "VM size of the system node pool."
  type        = string
}

variable "node_count" {
  description = "Node count of the system node pool."
  type        = number
}

variable "kubernetes_version" {
  description = "Kubernetes version, null for the AKS default."
  type        = string
  default     = null
}

variable "authorized_ip_ranges" {
  description = "CIDRs allowed to reach the API server; empty = no restriction."
  type        = list(string)
  default     = []
}

variable "pod_cidr" {
  description = "Overlay pod CIDR (not part of the VNet)."
  type        = string
  default     = "192.168.0.0/16"
}

variable "service_cidr" {
  description = "Kubernetes service CIDR (not part of the VNet); the cluster DNS gets its .10 address."
  type        = string
  default     = "172.16.0.0/16"
}

variable "tags" {
  description = "Resource tags."
  type        = map(string)
  default     = {}
}
