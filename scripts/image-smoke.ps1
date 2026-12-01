<#
.SYNOPSIS
    Builds the container image of one module, runs it and waits for its liveness probe to report UP.

.DESCRIPTION
    Uses docker/service.Dockerfile with --build-arg MODULE=<module>, tags the image chargeflow/<module>:dev,
    starts it with the "dev" profile and polls /actuator/health/liveness (60 s timeout). The container
    is always removed afterwards.

    Liveness does not check dependencies, but the services still need Kafka/Postgres/Redis to keep
    running (Flyway, listeners). Pass -WithInfra to run `docker compose up -d` first and join the
    compose network, so the container reaches kafka:19092, postgres and redis.

.EXAMPLE
    ./scripts/image-smoke.ps1 -Module session-service -WithInfra
#>
param(
    [Parameter(Mandatory)]
    [ValidateSet('ocpp-gateway', 'station-simulator', 'session-service', 'billing-service', 'api-dashboard', 'ocpi-service', 'anomaly-service')]
    [string]$Module,
    [switch]$WithInfra,
    [int]$TimeoutSeconds = 60
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$ports = @{
    'ocpp-gateway' = 8080; 'station-simulator' = 8081; 'session-service' = 8082
    'billing-service' = 8083; 'api-dashboard' = 8084; 'ocpi-service' = 8085; 'anomaly-service' = 8086
}
$schemas = @{
    'session-service' = '?currentSchema=session'; 'billing-service' = '?currentSchema=billing'
    'api-dashboard' = '?readOnlyMode=always'; 'ocpi-service' = '?currentSchema=ocpi'
    'anomaly-service' = '?currentSchema=anomaly'
}
$port = $ports[$Module]
$image = "chargeflow/${Module}:dev"
$name = "chargeflow-smoke-$Module"

docker build -f docker/service.Dockerfile --build-arg MODULE=$Module -t $image .
if ($LASTEXITCODE -ne 0) { throw "docker build failed for $Module" }

$runArgs = @('run', '-d', '--name', $name, '-p', "${port}:${port}", '-e', 'SPRING_PROFILES_ACTIVE=dev')
if ($WithInfra) {
    docker compose up -d --wait kafka postgres redis
    if ($LASTEXITCODE -ne 0) { throw 'docker compose up failed' }
    $runArgs += @('--network', 'chargeflow_default',
        '-e', 'KAFKA_BOOTSTRAP_SERVERS=kafka:19092', '-e', 'REDIS_HOST=redis',
        '-e', 'DB_PASSWORD=chargeflow', '-e', 'GATEWAY_URL=ws://localhost:8080/ocpp')
    if ($schemas.ContainsKey($Module)) {
        $runArgs += @('-e', "DB_URL=jdbc:postgresql://postgres:5432/chargeflow$($schemas[$Module])")
    }
}
$runArgs += $image

docker rm -f $name 2>$null | Out-Null
try {
    docker @runArgs | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "docker run failed for $Module" }
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    $up = $false
    while ((Get-Date) -lt $deadline) {
        try {
            $r = Invoke-RestMethod -Uri "http://localhost:$port/actuator/health/liveness" -TimeoutSec 2
            if ($r.status -eq 'UP') { $up = $true; break }
        } catch { }
        Start-Sleep -Seconds 2
    }
    if (-not $up) {
        docker logs --tail 40 $name
        throw "$Module did not report liveness UP within ${TimeoutSeconds}s"
    }
    Write-Host "UP  $Module ($image) on port $port"
}
finally {
    docker rm -f $name 2>$null | Out-Null
}
