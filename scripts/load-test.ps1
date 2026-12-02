<#
.SYNOPSIS
    Runs the k6 OCPP load test (load/k6/ocpp-sessions.js) against ChargeFlow on the kind cluster and
    collects the SLI, consumer lag and per-pod CPU/memory for the test window from Prometheus.

.DESCRIPTION
    Needs the cluster from `./scripts/kind-up.ps1 -WithObservability` (without observability only the
    k6 numbers are collected). Steps:
    1. scales the station-simulator Deployment to 0 so only k6 drives the gateway, and anomaly-service
       too when it exists (k6 uses one card for every VU, so it would only report overlaps and load
       the shared Postgres); both are restored at the end
    2. starts `kubectl port-forward svc/kps-prometheus` on a free local port (stopped at the end)
    3. runs grafana/k6 in Docker on the "kind" docker network against the gateway NodePort
       (ws://chargeflow-control-plane:30080/ocpp): ramp 0 -> -Stations over -Ramp, hold for -Duration
    4. samples `docker stats` of the kind node and the k6 container every 10 s
    5. waits until the three consumer groups (session-service, session-service-spend, billing-service) have committed lag 0 (kafka-consumer-groups.sh in kafka-0,
       at most -DrainMinutes), then queries Prometheus over the test window plus the drain
    6. writes load/results/<timestamp>-<n>st.json (k6 --summary-export) and
       load/results/<timestamp>-<n>st.cluster.json (stats API, Prometheus, docker stats)

    Exit code: k6's own code when it is non-zero (99 = a threshold, p95 RTT < 500 ms or checks > 99 %,
    failed); otherwise 97 when the consumers did not drain within -DrainMinutes, 98 when the window
    SLI (events applied within 2 s) is below -SloTarget (default 0.99), 0 when all of that passed.
    Each case prints a warning.

.EXAMPLE
    ./scripts/load-test.ps1 -Stations 1 -Duration 20s -Ramp 5s     # smoke
    ./scripts/load-test.ps1 -Stations 100 -Duration 5m             # ramp 1 min, hold 5 min
#>
param(
    [int]$Stations = 1,
    [string]$Duration = '5m',
    [string]$Ramp = '1m',
    [string]$Context = 'kind-chargeflow',
    [string]$Namespace = 'chargeflow',
    [string]$ObservabilityNamespace = 'observability',
    [string]$K6Image = 'grafana/k6:2.4.0',
    [string]$DockerNetwork = 'kind',
    [string]$GatewayUrl = 'ws://chargeflow-control-plane:30080/ocpp',
    [string]$KindNode = 'chargeflow-control-plane',
    [string]$ApiUrl = 'http://localhost:8084',
    [int]$DrainMinutes = 20,
    [double]$SloTarget = 0.99,
    [switch]$KeepSimulator
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$resultsDir = Join-Path $root 'load/results'
New-Item -ItemType Directory -Force $resultsDir | Out-Null

function ConvertTo-Seconds([string]$Text) {
    if ($Text -notmatch '^((?<h>\d+)h)?((?<m>\d+)m)?((?<s>\d+)s)?$' -or $Text -eq '') {
        throw "Invalid duration '$Text' (use e.g. 20s, 5m, 1m30s)"
    }
    return [int]$Matches['h'] * 3600 + [int]$Matches['m'] * 60 + [int]$Matches['s']
}

function Invoke-Kubectl {
    $ErrorActionPreference = 'Continue'
    $out = & kubectl --context $Context @args 2>&1
    if ($LASTEXITCODE -ne 0) { throw "kubectl $($args -join ' ') failed: $out" }
    return $out
}

function Get-FreePort {
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    try { $listener.Start(); return $listener.LocalEndpoint.Port } finally { $listener.Stop() }
}

function Get-Summary {
    try { return Invoke-RestMethod "$ApiUrl/api/stats/summary" -TimeoutSec 5 } catch { return $null }
}

# Sum of the LAG column of `kafka-consumer-groups.sh --describe` (committed offsets), or -1 when
# the group cannot be described.
function Get-CommittedLag([string]$Group) {
    $ErrorActionPreference = 'Continue'
    $out = & kubectl --context $Context -n $Namespace exec kafka-0 -- /opt/kafka/bin/kafka-consumer-groups.sh `
        --bootstrap-server localhost:19092 --describe --group $Group 2>$null
    if ($LASTEXITCODE -ne 0) { return -1 }
    $sum = 0
    foreach ($line in $out) {
        $c = $line.Trim() -split '\s+'
        if ($c.Count -ge 6 -and $c[0] -eq $Group -and $c[5] -match '^\d+$') { $sum += [long]$c[5] }
    }
    return $sum
}

$script:promUrl = $null
function Invoke-PromQuery([string]$Query, [double]$At) {
    $body = @{ query = $Query; time = $At.ToString([Globalization.CultureInfo]::InvariantCulture) }
    $r = Invoke-RestMethod "$script:promUrl/api/v1/query" -Body $body -TimeoutSec 30
    return @($r.data.result | ForEach-Object {
        $labels = [ordered]@{}
        foreach ($p in $_.metric.PSObject.Properties) { $labels[$p.Name] = $p.Value }
        [ordered]@{ labels = $labels; value = $_.value[1] }
    })
}

$rampSeconds = ConvertTo-Seconds $Ramp
$holdSeconds = ConvertTo-Seconds $Duration
$stamp = (Get-Date).ToUniversalTime().ToString('yyyyMMdd-HHmmss') + "-${Stations}st"
$k6Json = Join-Path $resultsDir "$stamp.json"
$clusterJson = Join-Path $resultsDir "$stamp.cluster.json"
$k6Name = "chargeflow-k6-$stamp"
$statsFile = Join-Path ([IO.Path]::GetTempPath()) "chargeflow-load-$stamp.dockerstats.jsonl"

$simulatorReplicas = $null
$anomalyReplicas = $null
$portForward = $null
$sampler = $null
$k6Exit = $null
try {
    Invoke-Kubectl cluster-info | Out-Null

    # ---- 1. simulator off --------------------------------------------------------------------------
    if (-not $KeepSimulator) {
        $simulatorReplicas = [int](Invoke-Kubectl -n $Namespace get deployment station-simulator -o 'jsonpath={.spec.replicas}')
        Write-Host "==> Scaling station-simulator from $simulatorReplicas to 0 (restored at the end)"
        Invoke-Kubectl -n $Namespace scale deployment/station-simulator --replicas=0 | Out-Null
        Invoke-Kubectl -n $Namespace wait --for=delete pod -l 'app.kubernetes.io/name=station-simulator' --timeout=90s 2>$null | Out-Null
        # Let the simulator's last events drain and one more 15 s scrape happen, so the window's
        # starting counter values do not include simulator traffic.
        Start-Sleep -Seconds 20

        # anomaly-service reads session.completed too: k6 uses one card (CARD-001) for every VU, so it
        # would only produce findings (noise) and extra load on the shared Postgres. Older installs
        # without the Deployment are fine.
        $anomalyReplicas = (Invoke-Kubectl -n $Namespace get deployment anomaly-service --ignore-not-found -o 'jsonpath={.spec.replicas}') -join ''
        if ($anomalyReplicas -match '^\d+$') {
            $anomalyReplicas = [int]$anomalyReplicas
            Write-Host "==> Scaling anomaly-service from $anomalyReplicas to 0 (restored at the end)"
            Invoke-Kubectl -n $Namespace scale deployment/anomaly-service --replicas=0 | Out-Null
            Invoke-Kubectl -n $Namespace wait --for=delete pod -l 'app.kubernetes.io/name=anomaly-service' --timeout=90s 2>$null | Out-Null
        } else {
            $anomalyReplicas = $null
        }
    }

    # ---- 2. Prometheus port-forward ----------------------------------------------------------------
    $ErrorActionPreference = 'Continue'
    & kubectl --context $Context -n $ObservabilityNamespace get svc kps-prometheus 2>&1 | Out-Null
    $hasPrometheus = $LASTEXITCODE -eq 0
    $ErrorActionPreference = 'Stop'
    if ($hasPrometheus) {
        $port = Get-FreePort
        $pfLog = Join-Path ([IO.Path]::GetTempPath()) "chargeflow-load-$stamp.port-forward.log"
        $portForward = Start-Process kubectl -PassThru -NoNewWindow -RedirectStandardOutput $pfLog `
            -RedirectStandardError "$pfLog.err" -ArgumentList @('--context', $Context, '-n', $ObservabilityNamespace,
                'port-forward', 'svc/kps-prometheus', "${port}:9090")
        $script:promUrl = "http://127.0.0.1:$port"
        $deadline = (Get-Date).AddSeconds(30)
        while ($true) {
            try { Invoke-RestMethod "$script:promUrl/-/ready" -TimeoutSec 2 | Out-Null; break }
            catch { if ((Get-Date) -gt $deadline) { throw "Prometheus port-forward on $port not ready" }; Start-Sleep 1 }
        }
        Write-Host "==> Prometheus at $script:promUrl (kubectl port-forward, pid $($portForward.Id))"
    } else {
        Write-Warning "svc/kps-prometheus not found in namespace ${ObservabilityNamespace}: collecting k6 numbers only"
    }

    $before = Get-Summary

    # ---- 3./4. k6 and docker stats -----------------------------------------------------------------
    $sampler = Start-Job -ArgumentList $KindNode, $k6Name, $statsFile -ScriptBlock {
        param($node, $k6, $file)
        while ($true) {
            $t = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
            foreach ($name in $node, $k6) {
                $line = docker stats --no-stream --format '{{json .}}' $name 2>$null
                if ($LASTEXITCODE -eq 0 -and $line) { "{`"t`":$t,`"s`":$line}" | Add-Content -Encoding utf8 $file }
            }
            Start-Sleep -Seconds 10
        }
    }

    $userArgs = @()
    if ($IsLinux) { $userArgs = @('--user', "$(id -u):$(id -g)") }   # write the summary as the caller
    Write-Host "==> k6 ${K6Image}: $Stations stations, ramp ${rampSeconds}s, hold ${holdSeconds}s -> $GatewayUrl"
    $start = [DateTimeOffset]::UtcNow
    $ErrorActionPreference = 'Continue'
    & docker run --rm -i --name $k6Name --network $DockerNetwork @userArgs -v "${root}/load:/load" $K6Image run `
        --summary-export "/load/results/$stamp.json" `
        -e "GATEWAY_URL=$GatewayUrl" -e "STATIONS=$Stations" -e "RAMP_SECONDS=$rampSeconds" -e "HOLD_SECONDS=$holdSeconds" `
        /load/k6/ocpp-sessions.js
    $k6Exit = $LASTEXITCODE
    $ErrorActionPreference = 'Stop'
    $end = [DateTimeOffset]::UtcNow
    Write-Host "==> k6 exit code $k6Exit ($([int]($end - $start).TotalSeconds) s)"

    # ---- 5. drain, then Prometheus -----------------------------------------------------------------
    # Drained = committed lag 0 for all consumer groups, read from Kafka itself. The client metric
    # records_lag counts from the fetch position, so it reads 0 while fetched records still wait.
    Write-Host "==> Waiting up to $DrainMinutes min for the consumers to drain (committed lag 0)"
    $lagAtEnd = [ordered]@{}
    foreach ($g in 'session-service', 'session-service-spend', 'billing-service') { $lagAtEnd[$g] = Get-CommittedLag $g }
    Write-Host "    committed lag when k6 ended: $(($lagAtEnd.GetEnumerator() | ForEach-Object { "$($_.Key)=$($_.Value)" }) -join ', ')"
    $drainDeadline = (Get-Date).AddMinutes($DrainMinutes)
    $drained = $false
    while ((Get-Date) -lt $drainDeadline) {
        $lags = @('session-service', 'session-service-spend', 'billing-service' | ForEach-Object { Get-CommittedLag $_ })
        if (($lags | Where-Object { $_ -ne 0 }).Count -eq 0) { $drained = $true; break }
        Start-Sleep -Seconds 10
    }
    $drainSeconds = [int]([DateTimeOffset]::UtcNow - $end).TotalSeconds
    Write-Host "    drained=$drained after $drainSeconds s"

    $prom = [ordered]@{}
    if ($script:promUrl) {
        Start-Sleep -Seconds 30   # one more scrape and rule evaluation after the drain
        $at = [DateTimeOffset]::UtcNow.ToUnixTimeSeconds()
        $w = "$($at - $start.ToUnixTimeSeconds())s"
        $ns = "namespace=~`"$Namespace|$ObservabilityNamespace`",container!=`"`",container!=`"POD`""
        $queries = [ordered]@{
            # Exact counter deltas over the window (no increase() extrapolation); valid without restarts
            # of session-service, see pod_restarts.
            sli_window                = "(sum(chargeflow_session_event_latency_seconds_bucket{le=`"2.0`"}) - sum(chargeflow_session_event_latency_seconds_bucket{le=`"2.0`"} offset $w)) / (sum(chargeflow_session_event_latency_seconds_count) - sum(chargeflow_session_event_latency_seconds_count offset $w))"
            events_applied            = "sum(chargeflow_session_event_latency_seconds_count) - sum(chargeflow_session_event_latency_seconds_count offset $w)"
            events_good               = "sum(chargeflow_session_event_latency_seconds_bucket{le=`"2.0`"}) - sum(chargeflow_session_event_latency_seconds_bucket{le=`"2.0`"} offset $w)"
            sli_5m_min                = "min_over_time(chargeflow:session_event_latency:good_ratio_5m[$w])"
            event_latency_p50_s       = "histogram_quantile(0.50, sum by (le) (increase(chargeflow_session_event_latency_seconds_bucket[$w])))"
            event_latency_p95_s       = "histogram_quantile(0.95, sum by (le) (increase(chargeflow_session_event_latency_seconds_bucket[$w])))"
            event_latency_p99_s       = "histogram_quantile(0.99, sum by (le) (increase(chargeflow_session_event_latency_seconds_bucket[$w])))"
            gateway_messages          = "sum by (outcome) (increase(chargeflow_gateway_messages_total[$w]))"
            gateway_msgs_per_s_peak   = "max_over_time(sum(rate(chargeflow_gateway_messages_total[1m]))[${w}:15s])"
            stops_per_min_peak        = "max_over_time((sum(rate(chargeflow_gateway_messages_total{action=`"StopTransaction`",outcome=`"ok`"}[1m])) * 60)[${w}:15s])"
            stations_connected_max    = "max_over_time(sum(chargeflow_gateway_stations_connected)[${w}:15s])"
            # Client-side lag from the fetch position (Micrometer Kafka client metrics), not committed lag.
            consumer_lag_max          = "max by (application) (max_over_time(kafka_consumer_fetch_manager_records_lag_max[$w]))"
            consumer_lag_sum_peak     ="max_over_time(sum by (application) (kafka_consumer_fetch_manager_records_lag)[${w}:15s])"
            cpu_cores_max             = "max_over_time(sum by (namespace, pod) (rate(container_cpu_usage_seconds_total{$ns}[1m]))[${w}:15s])"
            cpu_cores_avg             = "avg_over_time(sum by (namespace, pod) (rate(container_cpu_usage_seconds_total{$ns}[1m]))[${w}:15s])"
            cpu_throttled_ratio       = "sum by (namespace, pod) (increase(container_cpu_cfs_throttled_periods_total{$ns}[$w])) / sum by (namespace, pod) (increase(container_cpu_cfs_periods_total{$ns}[$w]))"
            memory_working_set_max    = "max_over_time(sum by (namespace, pod) (container_memory_working_set_bytes{$ns})[${w}:15s])"
            hikari_active_max         = "max by (application) (max_over_time(hikaricp_connections_active[$w]))"
            hikari_pending_max        = "max by (application) (max_over_time(hikaricp_connections_pending[$w]))"
            hikari_max                = "max by (application) (hikaricp_connections_max)"
            hikari_acquire_max_s      = "max by (application) (max_over_time(hikaricp_connections_acquire_seconds_max[$w]))"
            hikari_usage_avg_s        = "sum by (application) (increase(hikaricp_connections_usage_seconds_sum[$w])) / sum by (application) (increase(hikaricp_connections_usage_seconds_count[$w]))"
            # Kafka listener time per record, and the number of listener threads busy on average
            # (peak 1 m rate of listener seconds; session-service defaults to spring.kafka.listener.concurrency 6, billing-service to 3; the value used is not recorded in the result).
            listener_avg_s            = "sum by (application) (increase(spring_kafka_listener_seconds_sum[$w])) / sum by (application) (increase(spring_kafka_listener_seconds_count[$w]))"
            listener_max_s            = "max by (application) (max_over_time(spring_kafka_listener_seconds_max[$w]))"
            listener_busy_threads_peak = "max_over_time(sum by (application) (rate(spring_kafka_listener_seconds_sum[1m]))[${w}:15s])"
            kafka_send_avg_s          = "sum by (application) (increase(spring_kafka_template_seconds_sum[$w])) / sum by (application) (increase(spring_kafka_template_seconds_count[$w]))"
            kafka_send_max_s          = "max by (application) (max_over_time(spring_kafka_template_seconds_max[$w]))"
            gc_pause_max_s            = "max by (application) (max_over_time(jvm_gc_pause_seconds_max[$w]))"
            pod_restarts              = "sum by (pod) (increase(kube_pod_container_status_restarts_total{namespace=`"$Namespace`"}[$w]))"
        }
        foreach ($name in $queries.Keys) {
            $prom[$name] = [ordered]@{ query = $queries[$name]; result = @(Invoke-PromQuery $queries[$name] $at) }
        }
        $prom['_evaluated_at'] = $at
        $prom['_window'] = $w
    }

    # ---- 6. results --------------------------------------------------------------------------------
    $after = $null
    $stable = (Get-Date).AddSeconds(60)
    do { $prev = $after; Start-Sleep -Seconds 5; $after = Get-Summary }
    while ((Get-Date) -lt $stable -and ($null -eq $prev -or ($prev | ConvertTo-Json -Compress) -ne ($after | ConvertTo-Json -Compress)))

    Stop-Job $sampler; Remove-Job $sampler; $sampler = $null
    $samples = @()
    if (Test-Path $statsFile) {
        $samples = @(Get-Content $statsFile | ForEach-Object { $_ | ConvertFrom-Json })
        Remove-Item $statsFile
    }
    $docker = [ordered]@{}
    foreach ($group in $samples | Group-Object { $_.s.Name }) {
        $cpu = @($group.Group | ForEach-Object { [double]($_.s.CPUPerc -replace '%', '') })
        $docker[$group.Name] = [ordered]@{
            samples          = $group.Count
            cpu_percent_max  = ($cpu | Measure-Object -Maximum).Maximum
            cpu_percent_avg  = [math]::Round(($cpu | Measure-Object -Average).Average, 1)
            mem_usage_last   = ($group.Group | Select-Object -Last 1).s.MemUsage
        }
    }

    $report = [ordered]@{
        parameters    = [ordered]@{
            stations = $Stations; ramp_seconds = $rampSeconds; hold_seconds = $holdSeconds; k6_image = $K6Image
            gateway_url = $GatewayUrl; simulator_scaled_to_zero = (-not $KeepSimulator)
        }
        start_utc     = $start.ToString('o'); end_utc = $end.ToString('o')
        k6_exit_code  = $k6Exit
        k6_summary    = "$stamp.json"
        committed_lag_at_k6_end = $lagAtEnd
        drained       = $drained
        drain_seconds_after_k6 = $drainSeconds
        stats_before  = $before
        stats_after   = $after
        prometheus    = $prom
        docker_stats  = $docker
    }
    $report | ConvertTo-Json -Depth 12 | Set-Content -Encoding utf8 $clusterJson

    Write-Host ''
    Write-Host "Results: $k6Json"
    Write-Host "         $clusterJson"
    if ($before -and $after) {
        Write-Host ("Completed sessions +{0}, CDRs +{1}" -f ($after.sessions.completed - $before.sessions.completed), ($after.cdrCount - $before.cdrCount))
    }
    if ($prom.Count) {
        foreach ($k in 'sli_window', 'sli_5m_min', 'events_applied', 'event_latency_p95_s', 'gateway_msgs_per_s_peak', 'stops_per_min_peak', 'stations_connected_max') {
            Write-Host ("{0,-24} {1}" -f $k, (($prom[$k].result | ForEach-Object { $_.value }) -join ', '))
        }
        Write-Host ("{0,-24} {1}" -f 'consumer_lag_max', (($prom.consumer_lag_max.result | ForEach-Object { "$($_.labels.application)=$($_.value)" }) -join ', '))
    }
} finally {
    if ($sampler) { Stop-Job $sampler -ErrorAction SilentlyContinue; Remove-Job $sampler -Force -ErrorAction SilentlyContinue }
    $ErrorActionPreference = 'Continue'
    & docker rm -f $k6Name 2>&1 | Out-Null
    if ($portForward -and -not $portForward.HasExited) { Stop-Process -Id $portForward.Id -Force }
    if ($null -ne $simulatorReplicas) {
        Write-Host "==> Restoring station-simulator to $simulatorReplicas replica(s)"
        & kubectl --context $Context -n $Namespace scale deployment/station-simulator "--replicas=$simulatorReplicas" | Out-Null
    }
    if ($null -ne $anomalyReplicas) {
        Write-Host "==> Restoring anomaly-service to $anomalyReplicas replica(s)"
        & kubectl --context $Context -n $Namespace scale deployment/anomaly-service "--replicas=$anomalyReplicas" | Out-Null
    }
}
if ($null -eq $k6Exit) { exit 1 }
# The k6 thresholds only see the gateway; the SLO is judged on the Prometheus window SLI.
$code = $k6Exit
if (-not $drained) {
    Write-Warning "Consumers did not drain within $DrainMinutes min: the Prometheus numbers are a mid-drain snapshot"
    if ($code -eq 0) { $code = 97 }
}
$sliValue = if ($prom.Count -and $prom.sli_window.result) { [double]$prom.sli_window.result[0].value } else { $null }
if ($null -eq $sliValue -or [double]::IsNaN($sliValue)) {
    Write-Warning 'No window SLI (no Prometheus or no events): the SLO was not checked'
} elseif ($sliValue -lt $SloTarget) {
    Write-Warning ("Event-latency SLI {0} is below the SLO target {1}" -f $sliValue, $SloTarget)
    if ($code -eq 0) { $code = 98 }
}
exit $code
