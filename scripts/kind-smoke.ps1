<#
.SYNOPSIS
    End-to-end smoke test of ChargeFlow on the kind cluster created by scripts/kind-up.ps1.

.DESCRIPTION
    1. waits for every Deployment in the namespace to finish its rollout (3 min)
    2. polls http://localhost:8084/api/stats/summary until at least 3 sessions are completed
    3. OCPI: `kubectl port-forward svc/ocpi-service` for the duration of the check, then asserts
       GET /ocpi/versions answers 200 with status_code 1000 and version 2.2.1 and that Locations are
       served (with AUTH_ENABLED=true on ocpi-service it asserts 401 with status_code 2000 instead)
    4. checks the hardened containers: root filesystem read-only, /tmp writable, uid 10001
    5. restart test: `kubectl rollout restart` of session-service and ocpp-gateway while the
       simulator runs, waits for both rollouts and for completed sessions to keep growing
    6. stops the simulator (scale to 0), waits until the counts stop changing and asserts that
       every completed session has exactly one CDR: /api/cdrs totalItems == cdrCount ==
       sessions.completed (an ACTIVE session the simulator abandoned has no CDR, by design)

    Prints PASS or FAIL; exits non-zero on failure. Leaves the simulator scaled to 0
    (scale it back with `kubectl -n chargeflow scale deployment/station-simulator --replicas=1`).

.EXAMPLE
    ./scripts/kind-smoke.ps1
#>
param(
    [string]$Context = 'kind-chargeflow',
    [string]$Namespace = 'chargeflow',
    [string]$ApiUrl = 'http://localhost:8084',
    [int]$MinSessions = 3
)

$ErrorActionPreference = 'Stop'

function Invoke-Kubectl {
    $ErrorActionPreference = 'Continue'   # stderr of a native command must not throw (Windows PowerShell 5.1)
    $out = & kubectl --context $Context -n $Namespace @args 2>&1
    if ($LASTEXITCODE -ne 0) { throw "kubectl $($args -join ' ') failed: $out" }
    return $out
}

function Test-Kubectl {
    $ErrorActionPreference = 'Continue'
    & kubectl --context $Context -n $Namespace @args 2>&1 | Out-Null
    return $LASTEXITCODE -eq 0
}

function Wait-Until([string]$What, [scriptblock]$Condition, [int]$TimeoutSeconds) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (& $Condition) { return }
        Start-Sleep -Seconds 3
    }
    throw "Timed out after ${TimeoutSeconds}s waiting for $What"
}

function Get-Summary {
    try { return Invoke-RestMethod "$ApiUrl/api/stats/summary" -TimeoutSec 5 } catch { return $null }
}

function Format-Summary($s) {
    "sessions total=$($s.sessions.total) active=$($s.sessions.active) completed=$($s.sessions.completed) " +
    "incomplete=$($s.sessions.incomplete) cdrCount=$($s.cdrCount) stationsOnline=$($s.stationsOnline)"
}

# GET through a URL; returns @{ Status = <int>; Body = <parsed JSON or $null>; Headers = ... }, never throws
# on an HTTP error status (works with Windows PowerShell 5.1 and PowerShell 7).
function Invoke-Get([string]$Url) {
    try {
        $r = Invoke-WebRequest $Url -UseBasicParsing -TimeoutSec 5
        return @{ Status = [int]$r.StatusCode; Body = ($r.Content | ConvertFrom-Json); Headers = $r.Headers }
    } catch {
        $response = $_.Exception.Response
        if (-not $response) { return $null }   # connection refused, port-forward not up yet
        $body = $null
        if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
            try { $body = $_.ErrorDetails.Message | ConvertFrom-Json } catch { }
        }
        return @{ Status = [int]$response.StatusCode; Body = $body; Headers = $null }
    }
}

# OCPI (ocpi-service has no NodePort): a short-lived `kubectl port-forward` to the Service, then
# GET /ocpi/versions. With auth off (the chart default) it must answer 200 with OCPI status 1000 and
# list version 2.2.1, and the dev seed must give at least one Location; with AUTH_ENABLED=true in the
# service's ConfigMap a request without a token must get 401 with OCPI status 2000.
function Test-Ocpi([int]$LocalPort = 18085) {
    $authEnabled = ((Invoke-Kubectl get configmap ocpi-service-config -o 'jsonpath={.data.AUTH_ENABLED}') -join '').Trim()
    $log = Join-Path ([IO.Path]::GetTempPath()) 'chargeflow-ocpi-port-forward'
    $forward = Start-Process kubectl -PassThru -NoNewWindow `
        -ArgumentList @('--context', $Context, '-n', $Namespace, 'port-forward', 'svc/ocpi-service', "${LocalPort}:8085") `
        -RedirectStandardOutput "$log.out" -RedirectStandardError "$log.err"
    try {
        $base = "http://localhost:$LocalPort"
        $script:ocpiVersions = $null
        Wait-Until 'the OCPI port-forward' {
            $script:ocpiVersions = Invoke-Get "$base/ocpi/versions"
            $null -ne $script:ocpiVersions
        } 60
        $v = $script:ocpiVersions
        if ($authEnabled -eq 'true') {
            if ($v.Status -ne 401) { throw "GET /ocpi/versions without a token: expected 401 (auth on), got $($v.Status)" }
            if ($v.Body.status_code -ne 2000) { throw "401 body: expected OCPI status_code 2000, got '$($v.Body.status_code)'" }
            Write-Host '    auth on: GET /ocpi/versions without a token -> 401, status_code 2000'
            return
        }
        if ($v.Status -ne 200) { throw "GET /ocpi/versions: expected 200, got $($v.Status)" }
        if ($v.Body.status_code -ne 1000) { throw "GET /ocpi/versions: expected status_code 1000, got '$($v.Body.status_code)'" }
        if (@($v.Body.data | Where-Object { $_.version -eq '2.2.1' }).Count -ne 1) { throw 'GET /ocpi/versions does not list 2.2.1' }
        Write-Host "    GET /ocpi/versions -> 200, status_code 1000, 2.2.1 at $(@($v.Body.data)[0].url)"
        $locations = Invoke-Get "$base/ocpi/cpo/2.2.1/locations"
        if (-not $locations -or $locations.Status -ne 200 -or $locations.Body.status_code -ne 1000) {
            throw "GET /ocpi/cpo/2.2.1/locations failed: $($locations.Status) $($locations.Body.status_code)"
        }
        $count = @($locations.Body.data).Count
        if ($count -lt 1) { throw 'GET /ocpi/cpo/2.2.1/locations returned no Location (dev seed missing?)' }
        $evses = (@($locations.Body.data) | ForEach-Object { @($_.evses).Count } | Measure-Object -Sum).Sum
        $cdrs = Invoke-Get "$base/ocpi/cpo/2.2.1/cdrs?limit=1"
        Write-Host "    locations=$count evses=$evses cdrs X-Total-Count=$($cdrs.Headers['X-Total-Count'])"
    }
    finally {
        Stop-Process -Id $forward.Id -Force -ErrorAction SilentlyContinue
    }
}

function Wait-Rollout([string]$Deployment, [int]$TimeoutSeconds = 180) {
    Invoke-Kubectl rollout status "deployment/$Deployment" "--timeout=${TimeoutSeconds}s" | Out-Null
    Write-Host "    rolled out: $Deployment"
}

try {
    Write-Host "==> Waiting for all Deployments in namespace $Namespace (context $Context)"
    $deployments = @(Invoke-Kubectl get deployments -o 'jsonpath={.items[*].metadata.name}') -join ' ' -split '\s+' |
        Where-Object { $_ }
    if (-not $deployments) { throw "no Deployments found in namespace $Namespace" }
    foreach ($d in $deployments) { Wait-Rollout $d }

    Write-Host "==> Waiting for $MinSessions completed sessions at $ApiUrl/api/stats/summary"
    Wait-Until "$MinSessions completed sessions" {
        $s = Get-Summary
        $s -and $s.sessions.completed -ge $MinSessions
    } 300
    Write-Host "    $(Format-Summary (Get-Summary))"

    Write-Host '==> OCPI 2.2.1 through a port-forward to svc/ocpi-service'
    Test-Ocpi

    Write-Host '==> Checking container hardening (uid, read-only root filesystem, writable /tmp)'
    # '--' is quoted: PowerShell drops a bare -- when calling a function.
    foreach ($d in $deployments) {
        $uid = ((Invoke-Kubectl exec "deployment/$d" '--' id -u) -join '').Trim()
        if ($uid -ne '10001') { throw "${d}: expected uid 10001, got '$uid'" }
        $ErrorActionPreference = 'Continue'
        $touch = (& kubectl --context $Context -n $Namespace exec "deployment/$d" '--' touch /app/probe 2>&1) -join ' '
        $touchExit = $LASTEXITCODE
        $ErrorActionPreference = 'Stop'
        if ($touchExit -eq 0) { throw "${d}: root filesystem is writable (touch /app/probe succeeded)" }
        if ($touch -notmatch 'Read-only file system') { throw "${d}: unexpected error from touch /app/probe: $touch" }
        Invoke-Kubectl exec "deployment/$d" '--' touch /tmp/probe | Out-Null
        Write-Host "    ${d}: uid=10001, touch /app/probe -> Read-only file system, /tmp writable"
    }

    Write-Host '==> Restart test: rolling restart of session-service and ocpp-gateway while the simulator runs'
    $before = (Get-Summary).sessions.completed
    Invoke-Kubectl rollout restart deployment/session-service | Out-Null
    Invoke-Kubectl rollout restart deployment/ocpp-gateway | Out-Null
    Wait-Rollout 'session-service'
    Wait-Rollout 'ocpp-gateway'
    Wait-Until 'completed sessions to keep growing after the restart' {
        $s = Get-Summary
        $s -and $s.sessions.completed -ge ($before + $MinSessions)
    } 300
    Write-Host "    after restart: $(Format-Summary (Get-Summary))"

    Write-Host '==> Stopping the simulator and waiting for the counts to settle'
    Invoke-Kubectl scale deployment/station-simulator --replicas=0 | Out-Null
    Test-Kubectl wait --for=delete pod -l app.kubernetes.io/name=station-simulator --timeout=90s | Out-Null
    $last = ''; $stableSince = Get-Date
    Wait-Until 'the session and CDR counts to stop changing for 20 s' {
        $s = Get-Summary
        if (-not $s) { return $false }
        $now = Format-Summary $s
        if ($now -ne $script:last) { $script:last = $now; $script:stableSince = Get-Date; return $false }
        ((Get-Date) - $script:stableSince).TotalSeconds -ge 20
    } 240
    $final = Get-Summary
    $cdrs = Invoke-RestMethod "$ApiUrl/api/cdrs?size=1" -TimeoutSec 5
    Write-Host "    settled: $(Format-Summary $final); /api/cdrs totalItems=$($cdrs.totalItems)"
    if ($cdrs.totalItems -ne $final.cdrCount) {
        throw "/api/cdrs totalItems ($($cdrs.totalItems)) != cdrCount ($($final.cdrCount))"
    }
    if ($final.cdrCount -ne $final.sessions.completed) {
        throw "CDRs ($($final.cdrCount)) != completed sessions ($($final.sessions.completed)): a session was lost or billed twice"
    }

    Write-Host ''
    Write-Host "PASS  $($final.sessions.completed) completed sessions, $($final.cdrCount) CDRs, survived a rolling restart" -ForegroundColor Green
    exit 0
}
catch {
    Write-Host ''
    Write-Host "FAIL  $($_.Exception.Message)" -ForegroundColor Red
    exit 1
}
