<#
.SYNOPSIS
    Creates the kind cluster "chargeflow" and deploys ChargeFlow into it with Helm.

.DESCRIPTION
    1. creates the cluster from deploy/kind/kind-config.yaml (host ports 8080 and 8084), or reuses it
    2. builds the five images chargeflow/<module>:dev from docker/service.Dockerfile (skip with -SkipBuild)
    3. loads them into the cluster node with `kind load docker-image` (nothing is pulled from a registry)
    4. creates namespace "chargeflow" and the Secret "chargeflow-db" (local-development password)
    5. installs deploy/helm/chargeflow-infra, then deploy/helm/chargeflow, and waits for both

    Needs Docker, kind and kubectl. Helm is used from PATH when installed; otherwise the alpine/helm
    image is run on the cluster's docker network (see Invoke-Helm). Run scripts/kind-smoke.ps1 to test
    the deployment and scripts/kind-down.ps1 to delete the cluster.

.EXAMPLE
    ./scripts/kind-up.ps1
    ./scripts/kind-up.ps1 -SkipBuild
#>
param(
    [switch]$SkipBuild,
    [string]$Namespace = 'chargeflow'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$cluster = 'chargeflow'
$context = "kind-$cluster"
$helmImage = 'alpine/helm:3.19.0'
$modules = [ordered]@{
    'ocpp-gateway' = 8080; 'station-simulator' = 8081; 'session-service' = 8082
    'billing-service' = 8083; 'api-dashboard' = 8084
}

function Assert-Command([string]$Name, [string]$Hint) {
    if (-not (Get-Command $Name -ErrorAction SilentlyContinue)) { throw "$Name not found. $Hint" }
}

# True when nothing listens on 127.0.0.1:$Port (the address kind-config.yaml binds). A bind attempt
# works the same with pwsh on Windows, Linux and macOS.
function Test-PortFree([int]$Port) {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $Port)
    try { $listener.Start(); return $true }
    catch [Net.Sockets.SocketException] { return $false }
    finally { $listener.Stop() }
}

# Runs a native command, failing on a non-zero exit code; stderr is shown, not thrown.
function Invoke-Native([string]$What, [scriptblock]$Command) {
    $ErrorActionPreference = 'Continue'
    & $Command @args
    if ($LASTEXITCODE -ne 0) { throw "$What failed (exit code $LASTEXITCODE)" }
}

# The single place that decides how Helm runs. Chart paths are relative to the repository root.
# With a helm binary on PATH it is used directly. Otherwise the alpine/helm image runs on the "kind"
# docker network with the cluster's internal kubeconfig (API server chargeflow-control-plane:6443),
# so no host networking is needed on Docker Desktop.
function Invoke-Helm {
    if (Get-Command helm -ErrorAction SilentlyContinue) {
        Invoke-Native "helm $($args[0])" { helm --kube-context $context @args } @args
        return
    }
    $kubeconfig = Join-Path ([IO.Path]::GetTempPath()) "chargeflow-kind-internal.kubeconfig"
    Invoke-Native 'kind get kubeconfig' { kind get kubeconfig --internal --name $cluster | Set-Content -Encoding ascii $kubeconfig }
    Invoke-Native "helm $($args[0]) (docker)" {
        docker run --rm --network kind -v "${kubeconfig}:/root/.kube/config:ro" -v "${root}:/repo:ro" -w /repo `
            $helmImage --kube-context $context @args
    } @args
}

Assert-Command docker 'Install Docker Desktop.'
Assert-Command kind 'Install it with: winget install Kubernetes.kind (then open a new terminal).'
Assert-Command kubectl 'Docker Desktop ships kubectl; or: winget install Kubernetes.kubectl'

# ---- cluster ----------------------------------------------------------------------------------
$existing = @(kind get clusters 2>$null)
if ($existing -contains $cluster) {
    Write-Host "==> Reusing kind cluster '$cluster'"
} else {
    foreach ($port in 8080, 8084) {
        if (-not (Test-PortFree $port)) { throw "Port $port is in use (compose apps profile or scripts/demo.ps1 still running?)." }
    }
    Write-Host "==> Creating kind cluster '$cluster'"
    Invoke-Native 'kind create cluster' { kind create cluster --config deploy/kind/kind-config.yaml --wait 120s }
}
Invoke-Native 'kubectl cluster-info' { kubectl --context $context cluster-info | Out-Null }

# ---- images -----------------------------------------------------------------------------------
foreach ($module in $modules.Keys) {
    $image = "chargeflow/${module}:dev"
    if (-not $SkipBuild) {
        Write-Host "==> Building $image"
        Invoke-Native "docker build $module" {
            docker build -q -f docker/service.Dockerfile --build-arg MODULE=$module --build-arg PORT=$($modules[$module]) -t $image .
        }
    }
    Write-Host "==> Loading $image into the cluster"
    Invoke-Native "kind load $image" { kind load docker-image $image --name $cluster }
}

# ---- namespace and DB secret ------------------------------------------------------------------
Write-Host "==> Namespace '$Namespace' and Secret 'chargeflow-db'"
Invoke-Native 'create namespace' {
    kubectl --context $context create namespace $Namespace --dry-run=client -o yaml | kubectl --context $context apply -f - | Out-Null
}
# The documented local-development password (see README); a real cluster gets this Secret from its
# secret store and the charts only reference it (db.existingSecret).
Invoke-Native 'create secret' {
    kubectl --context $context -n $Namespace create secret generic chargeflow-db --from-literal=password=chargeflow `
        --dry-run=client -o yaml | kubectl --context $context apply -f - | Out-Null
}

# ---- charts -----------------------------------------------------------------------------------
Write-Host '==> Installing chargeflow-infra (Kafka, Postgres, Redis)'
Invoke-Helm upgrade --install chargeflow-infra deploy/helm/chargeflow-infra -n $Namespace --wait --timeout 10m
Write-Host '==> Installing chargeflow (the five services)'
Invoke-Helm upgrade --install chargeflow deploy/helm/chargeflow -n $Namespace --wait --timeout 10m

Write-Host ''
Write-Host 'ChargeFlow is running on kind:'
Write-Host '    Dashboard   http://localhost:8084'
Write-Host '    OCPP        ws://localhost:8080/ocpp/<stationId>'
Write-Host "    Pods        kubectl --context $context -n $Namespace get pods"
Write-Host '    Test        ./scripts/kind-smoke.ps1'
Write-Host '    Tear down   ./scripts/kind-down.ps1'
