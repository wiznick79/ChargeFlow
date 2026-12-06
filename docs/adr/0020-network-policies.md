# ADR 0020: Ingress NetworkPolicies for the ChargeFlow pods

- Status: Accepted
- Date: 2026-12-06

## Context

A security review found that the chart defines no NetworkPolicy, although AKS runs Azure CNI powered by
Cilium with `network_policy = "cilium"` (`deploy/terraform/modules/aks/main.tf`, [ADR 0015](0015-azure-target.md))
and so would enforce them. Today any pod in the cluster (cert-manager, Argo CD, the ingress controller, a
`kubectl run` debug pod, a compromised workload) can open a connection to every ChargeFlow service and its
`/actuator` endpoints (`health`, `info`, `metrics`, `prometheus`), which are unauthenticated by design
([ADR 0010](0010-authentication.md)). The public side is already narrow: the Ingress routes only `/ocpp`,
`/api`, `/ocpi`, `/admin` and the four dashboard files ([ADR 0018](0018-azure-dashboard-access.md)), and the
pods run non-root, with a read-only root file system and no capabilities.

Who legitimately connects to a ChargeFlow pod:

| Source | Target | Why |
|---|---|---|
| web application routing NGINX (namespace `app-routing-system`) | ocpp-gateway, api-dashboard, ocpi-service, session-service | the Ingress backends (`templates/ingress.yaml`) |
| station-simulator | ocpp-gateway | in-cluster demo stations ([ADR 0019](0019-in-cluster-simulator.md)) |
| Prometheus (namespace `observability`, kube-prometheus-stack) | every service | `/actuator/prometheus`, only where `metrics.serviceMonitor.enabled` (kind with `-WithObservability`; not on Azure) |
| kubelet (the node) | every service | startup, liveness and readiness probes |

The services do not call each other over HTTP (they talk through Kafka, Postgres and Redis), and
`kubectl port-forward` enters the pod's network namespace through the kubelet, so it is not subject to
NetworkPolicy.

## Decision

1. **A values switch, `networkPolicy.enabled`.** Off in `values.yaml`, on in `values-azure.yaml`. kind's
   default CNI (kindnet) does not enforce NetworkPolicy, so the kind setup leaves it off: the objects would
   be inert and suggest a protection that is not there. On a kind cluster with an enforcing CNI (Calico,
   Cilium) it would also need a rule for the NodePorts, which this ADR does not add.
2. **Default-deny ingress for the ChargeFlow pods**: `chargeflow-default-deny-ingress` selects the pods by
   the chart's labels (`app.kubernetes.io/part-of: chargeflow`, `component: service`, `instance: <release>`),
   not the whole namespace (`podSelector: {}`). cert-manager creates its HTTP-01 solver pods in the
   `chargeflow` namespace (the Certificate's namespace) and NGINX must reach them for every issuance and
   renewal; a namespace-wide deny would break the certificate 60 days after the first apply.
3. **One allow policy per service that has a caller**, `<service>-ingress`, each rule limited to the
   service's own container port (TCP):
   - from the namespace `networkPolicy.ingressControllerNamespace` (`app-routing-system`) to the four
     Ingress backends, when `ingress.enabled`. Only a `namespaceSelector` (by `kubernetes.io/metadata.name`,
     which Kubernetes sets on every namespace): the add-on's operator owns that namespace and runs only the
     NGINX controller there, and the controller's pod labels are not documented by Microsoft, so a pod
     selector would be a guess that silently breaks every route if it is wrong;
   - from the station-simulator pods to ocpp-gateway, when `simulator.enabled`;
   - from the namespace `networkPolicy.prometheusNamespace` (`observability`) to every service, when
     `metrics.serviceMonitor.enabled`.
   billing-service and anomaly-service (and station-simulator) get no allow policy: only the probes reach
   them.
4. **Kubelet probes need no rule.** Cilium allows ingress from the local host to its endpoints by default
   (agent option `allow-localhost`), exactly so that the kubelet's probes work; the probes use the
   container port from the node. A first apply checks it (below) instead of adding a rule for the node
   addresses: AKS documents that with Cilium a NetworkPolicy cannot use `ipBlock` to allow node or pod IPs.
5. **Egress is not restricted.** Considered: default-deny egress plus DNS (kube-dns), the Postgres delegated
   subnet (5432), the private-endpoint subnet (Redis 10000, Event Hubs Kafka 9093) and the Anthropic API
   for anomaly-service. Rejected for now, because:
   - the Anthropic API is a public name behind changing addresses. A Kubernetes NetworkPolicy has only
     `ipBlock`; name-based egress (`CiliumNetworkPolicy` `toFQDNs`) is offered on AKS only with Advanced
     Container Networking Services, a paid add-on. Without it anomaly-service would need `0.0.0.0/0:443`,
     which gives nothing on exactly the pod an egress rule would matter for;
   - the backend CIDRs derive from the Terraform variable `vnet_address_space` (`modules/network`
     `cidrsubnet` calls) and are not passed to the chart today; they would need a new Terraform output,
     addons value and Argo CD parameter chain, all unverifiable from here;
   - a wrong egress rule fails late and quietly (Kafka and JDBC timeouts in all services, readiness flaps),
     while the review finding is about ingress, which this ADR closes. Key Vault needs no egress from the
     app pods at all: the Secrets Store CSI driver on the node fetches the secrets.
   Revisit with a cluster at hand: an `ipBlock` for the VNet's two data subnets plus DNS, applied and
   observed with the smoke test, and `toFQDNs` if ACNS is ever enabled.
6. **Render assertions** in `scripts/helm-azure-check.ps1`: no NetworkPolicy with the default values;
   with the Azure values exactly the five policies above, the default deny selecting every Deployment's
   pods by label, the ingress controller namespace reaching exactly the Ingress backends, the simulator
   reaching only ocpp-gateway, every rule on the target service's own port, no `ipBlock`, no rule without a
   source, no egress; with the ServiceMonitor on, `observability` reaching every service; with
   `simulator.enabled=false`, no simulator source. The CI `charts` job renders and validates the policies
   with kubeconform.

## Consequences

- Inside the cluster, only NGINX, the simulator and (on kind with observability) Prometheus can open a
  connection to a ChargeFlow service; `/actuator` stays reachable for the probes and `kubectl port-forward`
  (diagnostics in `docs/azure.md` keep working).
- A new public route to another service needs both an Ingress path and the service name in the
  `$ingressBackends` list of `templates/networkpolicy.yaml`; the render check fails if they differ.
- A future in-cluster caller (a second consumer of `/actuator`, a service-to-service HTTP call) needs an
  allow rule, or it times out.
- Not verified on Azure. A real apply must check:
  1. `kubectl -n chargeflow get networkpolicy` lists the five policies, and every Deployment becomes Ready
     (probes from the host pass; if pods stay unready with probe timeouts, check
     `kubectl -n kube-system exec ds/cilium -- cilium-dbg config --all | grep -i allow-localhost`);
  2. `kubectl get ns app-routing-system` exists and `kubectl -n app-routing-system get pods` shows the
     NGINX controller there;
  3. `scripts/azure-smoke.ps1` passes: checks 10-19 exercise all four Ingress backends through NGINX,
     including the `/ocpp` WebSocket;
  4. the in-cluster simulator keeps producing CDRs (`/api/cdrs` count rises), i.e. simulator -> gateway works;
  5. a pod outside the allow list cannot connect, for example
     `kubectl run np-probe -n default --rm -i --restart=Never --image=curlimages/curl -- curl -sS -m 5 http://api-dashboard.chargeflow:8084/actuator/health`
     must time out (the same from a throwaway pod in the `chargeflow` namespace);
  6. the certificate still issues on a fresh apply (`kubectl -n chargeflow get certificate chargeflow-tls`
     Ready), which shows the HTTP-01 solver pods are not caught by the default deny.
