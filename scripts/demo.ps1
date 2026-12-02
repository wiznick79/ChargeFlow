<#
.SYNOPSIS
    Starts the complete ChargeFlow stack for a demo: infrastructure, the four services and the simulator.

.DESCRIPTION
    1. docker compose up (Kafka, Postgres, Redis) and waits until all three are healthy
    2. builds the jars (skip with -SkipBuild if they are current)
    3. starts gateway, session, billing, anomaly, OCPI and API with the "dev" profile, waits for their
       health endpoints
    4. starts the station simulator (fast, seeded, with a little failure injection)
    5. opens the dashboard at http://localhost:8084

    Logs go to target/demo-logs. Stop everything with scripts/stop-demo.ps1.

.EXAMPLE
    ./scripts/demo.ps1
    ./scripts/demo.ps1 -SkipBuild -Stations 6 -NoBrowser
#>
param(
    [switch]$SkipBuild,
    [switch]$NoBrowser,
    [int]$Stations = 4
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$pidFile = Join-Path $root 'target/demo.pids'
if (Test-Path $pidFile) {
    $alive = Get-Content $pidFile | Where-Object { $_ -and (Get-Process -Id $_ -ErrorAction SilentlyContinue) }
    if ($alive) { throw "A demo is already running (PIDs: $($alive -join ', ')). Run scripts/stop-demo.ps1 first." }
}

function Wait-Until([string]$What, [scriptblock]$Condition, [int]$TimeoutSeconds = 120) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (& $Condition) { return }
        Start-Sleep -Seconds 2
    }
    throw "Timed out after ${TimeoutSeconds}s waiting for $What"
}

Write-Host '==> Starting infrastructure (Kafka, Postgres, Redis)'
# docker compose writes its progress ("Network ... Creating", "Container ... Running") to stderr. With
# $ErrorActionPreference = 'Stop' a merged stderr line is a terminating error, so relax it for this one
# native call and judge success by the exit code instead.
$ErrorActionPreference = 'Continue'
docker compose up -d 2>&1 | Out-Null
$composeExit = $LASTEXITCODE
$ErrorActionPreference = 'Stop'
if ($composeExit -ne 0) { throw "docker compose up failed (exit code $composeExit). Is Docker Desktop running?" }
foreach ($container in 'chargeflow-kafka', 'chargeflow-postgres', 'chargeflow-redis') {
    Wait-Until "$container to be healthy" { (docker inspect -f '{{.State.Health.Status}}' $container 2>$null) -eq 'healthy' }
}

if (-not $SkipBuild) {
    Write-Host '==> Building (mvn -DskipTests package)'
    mvn -B -q -DskipTests package
    if ($LASTEXITCODE -ne 0) { throw 'Build failed' }
}

$logDir = Join-Path $root 'target/demo-logs'
New-Item -ItemType Directory -Force $logDir | Out-Null
$pids = @()

function Start-Service([string]$Module, [string[]]$ExtraArgs = @()) {
    $jar = Get-ChildItem (Join-Path $root "$Module/target") -Filter "$Module-*.jar" -ErrorAction SilentlyContinue |
        Where-Object { $_.Name -notmatch 'plain|sources' } | Select-Object -First 1
    if (-not $jar) { throw "No jar for $Module. Run without -SkipBuild." }
    $arguments = @('-jar', $jar.FullName, '--spring.profiles.active=dev') + $ExtraArgs
    $process = Start-Process java -ArgumentList $arguments -PassThru -WindowStyle Hidden `
        -RedirectStandardOutput (Join-Path $logDir "$Module.log") -RedirectStandardError (Join-Path $logDir "$Module.err")
    $script:pids += $process.Id
    Set-Content -Path $pidFile -Value $script:pids
    return $process
}

Write-Host '==> Starting services'
New-Item -ItemType Directory -Force (Split-Path $pidFile) | Out-Null
# anomaly-service starts before api-dashboard: the API reads the anomaly schema that this service migrates.
$services = [ordered]@{
    'ocpp-gateway' = 8080; 'session-service' = 8082; 'billing-service' = 8083
    'anomaly-service' = 8086; 'ocpi-service' = 8085; 'api-dashboard' = 8084
}
foreach ($module in $services.Keys) { Start-Service $module | Out-Null }
foreach ($module in $services.Keys) {
    $port = $services[$module]
    Wait-Until "$module on port $port" {
        try { (Invoke-RestMethod "http://localhost:$port/actuator/health" -TimeoutSec 2).status -eq 'UP' } catch { $false }
    } 120
    Write-Host "    $module is up (http://localhost:$port)"
}

Write-Host "==> Starting the simulator with $Stations stations"
Start-Service 'station-simulator' @("--chargeflow.simulator.stations=$Stations") | Out-Null

Write-Host ''
Write-Host 'ChargeFlow is running:'
Write-Host '    Dashboard   http://localhost:8084'
Write-Host '    API docs    http://localhost:8084/swagger-ui.html'
Write-Host '    OCPI        http://localhost:8085/ocpi/versions'
Write-Host '    Logs        target/demo-logs'
Write-Host '    Stop with   ./scripts/stop-demo.ps1'
if (-not $NoBrowser) { Start-Process 'http://localhost:8084' }
