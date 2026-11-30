<#
.SYNOPSIS
    Stops the processes started by scripts/demo.ps1.

.PARAMETER Infra
    Also stop the Docker Compose infrastructure (data is kept; add -Volumes to delete it too).

.EXAMPLE
    ./scripts/stop-demo.ps1
    ./scripts/stop-demo.ps1 -Infra -Volumes
#>
param(
    [switch]$Infra,
    [switch]$Volumes
)

$root = Split-Path -Parent $PSScriptRoot
Set-Location $root
$pidFile = Join-Path $root 'target/demo.pids'

if (Test-Path $pidFile) {
    foreach ($id in Get-Content $pidFile) {
        if ($id -and (Get-Process -Id $id -ErrorAction SilentlyContinue)) {
            Stop-Process -Id $id -Force
            Write-Host "Stopped process $id"
        }
    }
    Remove-Item $pidFile
} else {
    Write-Host 'No demo processes recorded.'
}

if ($Infra) {
    if ($Volumes) { docker compose down -v } else { docker compose down }
}
