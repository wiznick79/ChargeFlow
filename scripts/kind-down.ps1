<#
.SYNOPSIS
    Deletes the kind cluster "chargeflow" created by scripts/kind-up.ps1, with all its data.

.EXAMPLE
    ./scripts/kind-down.ps1
#>
$ErrorActionPreference = 'Stop'
$cluster = 'chargeflow'

if (-not (Get-Command kind -ErrorAction SilentlyContinue)) { throw 'kind not found (winget install Kubernetes.kind).' }

$ErrorActionPreference = 'Continue'
if (@(kind get clusters 2>$null) -contains $cluster) {
    kind delete cluster --name $cluster
    if ($LASTEXITCODE -ne 0) { throw "kind delete cluster failed (exit code $LASTEXITCODE)" }
} else {
    Write-Host "No kind cluster named '$cluster'."
}
