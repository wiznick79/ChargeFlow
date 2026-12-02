#Requires -Version 7.4

<#
.SYNOPSIS
    Demo traffic for a deployed ChargeFlow: starts a few simulated stations in local Docker containers
    that connect to the gateway at wss://<host>/ocpp, so the dashboard has live data.

.DESCRIPTION
    Runs on your laptop with local Docker (the image is built here from docker/service.Dockerfile, not
    pulled from ACR). For each station CF-001..CF-00N (-Stations, 1..10, default 3) it
      1. registers a credential: PUT https://<host>/admin/stations/<id>/credential with the operator
         token (Bearer); the response `secret` is kept in memory only,
      2. starts ONE container named chargeflow-demo-<id> (label chargeflow.demo=traffic) that simulates
         exactly that station (CHARGEFLOW_SIMULATOR_STATIONS=1, CHARGEFLOW_SIMULATOR_FIRSTSTATIONINDEX=n).
         The simulator has one password per container, hence one container per station.
    Then it prints the dashboard URL and runs until Ctrl+C. A `finally` block removes every container
    labelled chargeflow.demo=traffic. -Stop removes them without starting anything.

    Every registration replaces the station's previous secret (the PUT rotates it), so stations that
    were registered earlier, for example by azure-smoke.ps1, lose their old secret.

    Secrets: the operator token is a SecureString (-OperatorToken) or the environment variable
    CHARGEFLOW_API_TOKEN. It is never printed. A station secret is never printed, written to a file, put
    on a docker command line or in an error message: it reaches the container through this process's
    environment and `docker run -e CHARGEFLOW_SIMULATOR_STATIONPASSWORD` (name only, no value), and is
    removed from the environment right after the container started.

    Certificates: -SkipCertificateCheck only affects the PUT. The simulated stations run in containers
    and need a certificate their JVM trusts, so they work only against a trusted (production, not Let's
    Encrypt staging) certificate. The script checks the host certificate with one TLS handshake and
    warns when it is not trusted; it does not fail.

    -DryRun prints every docker and HTTP step with secrets masked and runs nothing (no docker, no
    HTTP, no TLS handshake). -SelfTest unit-tests the pure helpers; it runs no docker and no HTTP.
    Needs pwsh 7.4+. Exit codes: 0 ok, 2 invalid or missing input, 3 self-test failed, 4 docker is
    not usable, 5 image build failed, 6 credential registration failed, 7 container start failed.

.EXAMPLE
    pwsh scripts/azure-demo-traffic.ps1 -SelfTest
.EXAMPLE
    pwsh scripts/azure-demo-traffic.ps1 -Host demo.example.com -Stations 2 -DryRun
.EXAMPLE
    $t = Read-Host -AsSecureString 'operator token'
    pwsh scripts/azure-demo-traffic.ps1 -Host <ingress_host> -Stations 3 -OperatorToken $t
.EXAMPLE
    pwsh scripts/azure-demo-traffic.ps1 -Stop
#>
[CmdletBinding()]
param(
    # $Host is a PowerShell automatic variable, so the parameter is HostName with the alias -Host.
    [Alias('Host')]
    [string] $HostName = '',
    [ValidateRange(1, 10)]
    [int] $Stations = 3,
    [SecureString] $OperatorToken,
    [switch] $SkipCertificateCheck,
    [switch] $Stop,
    [switch] $DryRun,
    [switch] $SelfTest
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$ExitCodes = [ordered]@{
    Pass     = 0
    Input    = 2
    SelfTest = 3
    Docker   = 4
    Build    = 5
    Register = 6
    Run      = 7
}

$ImageTag = 'chargeflow/station-simulator:azure-demo'
$DemoLabel = 'chargeflow.demo=traffic'
$PasswordEnvName = 'CHARGEFLOW_SIMULATOR_STATIONPASSWORD'
$MaxStations = 10

# ---- pure helpers (covered by -SelfTest) -----------------------------------------------------------

function ConvertTo-PlainText([SecureString] $Secure) {
    if ($null -eq $Secure) { return $null }
    return [System.Net.NetworkCredential]::new('', $Secure).Password
}

# The parameter if given, else the environment variable as a SecureString, else $null.
function Resolve-Secret([SecureString] $Value, [string] $EnvName) {
    if ($null -ne $Value -and $Value.Length -gt 0) { return $Value }
    $fromEnv = [Environment]::GetEnvironmentVariable($EnvName)
    if ([string]::IsNullOrEmpty($fromEnv)) { return $null }
    return ConvertTo-SecureString -String $fromEnv -AsPlainText -Force
}

function ConvertTo-Base64Utf8([string] $Text) {
    return [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($Text))
}

# Replaces every occurrence of each non-empty secret (and of its base64 form) with ***.
function Hide-Secret([string] $Text, [string[]] $Secrets) {
    if ($null -eq $Text) { return $Text }
    foreach ($s in $Secrets) {
        if ([string]::IsNullOrEmpty($s)) { continue }
        $Text = $Text.Replace($s, '***').Replace((ConvertTo-Base64Utf8 $s), '***')
    }
    return $Text
}

# A bare DNS name: no scheme, port, path, user info or trailing dot.
function Test-HostName([string] $Name) {
    return $Name -match '^(?=.{1,253}$)([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$'
}

function Test-StationCount($Count) {
    return ($Count -is [int]) -and $Count -ge 1 -and $Count -le $MaxStations
}

# CF-001..CF-00N; the id format of the simulator (prefix CF-, three digits).
function Get-DemoStationIds([int] $Count) {
    if (-not (Test-StationCount $Count)) { throw "the number of stations must be 1..$MaxStations (got $Count)" }
    return @(1..$Count | ForEach-Object { 'CF-{0:d3}' -f $_ })
}

function Get-ContainerName([string] $StationId) { return "chargeflow-demo-$StationId" }

# The arguments of `docker run` for the station with the given index. There is deliberately no secret
# parameter: the password is passed by name only (-e NAME) and read from the environment of the docker
# client process, so it can never end up in this array.
function New-SimulatorDockerArgs {
    param(
        [Alias('Host')]
        [Parameter(Mandatory)][string] $HostName,
        [Parameter(Mandatory)][int] $Index
    )
    if (-not (Test-HostName $HostName)) { throw "not a host name: $HostName" }
    if ($Index -lt 1) { throw "the station index must be >= 1 (got $Index)" }
    $id = 'CF-{0:d3}' -f $Index
    return @(
        'run', '-d', '--rm',
        '--label', $DemoLabel,
        '--name', (Get-ContainerName $id),
        '-e', $PasswordEnvName,
        '-e', "CHARGEFLOW_SIMULATOR_GATEWAYURL=wss://$HostName/ocpp",
        '-e', 'CHARGEFLOW_SIMULATOR_STATIONS=1',
        '-e', "CHARGEFLOW_SIMULATOR_FIRSTSTATIONINDEX=$Index",
        '-e', 'SPRING_PROFILES_ACTIVE=dev',
        $ImageTag
    )
}

# A one-line reason for a failed credential PUT. Only exceptions of HTTP answers carry a Response (and
# only those have the status); HttpRequestException (TLS, DNS, connection) and TaskCanceledException
# (timeout) have none, and reading a missing property throws under StrictMode. Never includes request
# headers: only the HTTP status or the exception class and message.
function Get-PutFailureDescription($ErrorRecord) {
    $ex = $ErrorRecord.Exception
    $status = 0
    $prop = $ex.PSObject.Properties['Response']
    if ($null -ne $prop -and $null -ne $prop.Value) {
        $sc = $prop.Value.PSObject.Properties['StatusCode']
        if ($null -ne $sc) { $status = [int]$sc.Value }
    }
    if ($status -eq 401 -or $status -eq 403) { return "HTTP ${status}: the operator token is wrong or has no admin rights" }
    if ($status -ne 0) { return "HTTP $status" }
    while ($null -ne $ex.InnerException) { $ex = $ex.InnerException }
    return "$($ex.GetType().Name): $($ex.Message)"
}

function Get-BuildArgs {
    return @('build', '-f', 'docker/service.Dockerfile', '--build-arg', 'MODULE=station-simulator',
        '--build-arg', 'PORT=8081', '-t', $ImageTag, '.')
}

function Get-CredentialUrl([string] $HostName, [string] $StationId) {
    if (-not (Test-HostName $HostName)) { throw "not a host name: $HostName" }
    return "https://$HostName/admin/stations/" + [Uri]::EscapeDataString($StationId) + '/credential'
}

function Get-DashboardUrl([string] $HostName) {
    if (-not (Test-HostName $HostName)) { throw "not a host name: $HostName" }
    return "https://$HostName/"
}

# ---- self-test ---------------------------------------------------------------------------------------

function Invoke-SelfTest {
    function Assert([string] $Name, [bool] $Condition) {
        $script:selfTestCount++
        if ($Condition) { Write-Host "ok    $Name" }
        else { Write-Host "FAIL  $Name" -ForegroundColor Red; $script:selfTestFailures++ }
    }
    function Throws([scriptblock] $Block) {
        try { & $Block | Out-Null; return $false } catch { return $true }
    }
    $script:selfTestCount = 0
    $script:selfTestFailures = 0

    Assert 'station ids for 3' ((Get-DemoStationIds 3) -join ',' -ceq 'CF-001,CF-002,CF-003')
    Assert 'one station id' ((Get-DemoStationIds 1) -join ',' -ceq 'CF-001')
    Assert 'ten station ids end with CF-010' ((Get-DemoStationIds 10)[-1] -ceq 'CF-010')
    Assert 'zero stations rejected' (Throws { Get-DemoStationIds 0 })
    Assert 'eleven stations rejected' (Throws { Get-DemoStationIds 11 })
    Assert 'count 0 invalid' (-not (Test-StationCount 0))
    Assert 'count 11 invalid' (-not (Test-StationCount 11))
    Assert 'count 1 and 10 valid' ((Test-StationCount 1) -and (Test-StationCount 10))

    Assert 'host accepted: demo host' (Test-HostName 'chargeflow-abc123.polandcentral.cloudapp.azure.com')
    foreach ($bad in 'a/b', 'https://a.b', 'a.b/ocpp', 'a.b:443', 'a b.c', 'localhost', '', 'user@a.b') {
        Assert "host rejected: '$bad'" (-not (Test-HostName $bad))
    }

    $a = New-SimulatorDockerArgs -Host 'h.example.com' -Index 2
    $joined = $a -join ' '
    $pw = [array]::IndexOf($a, $PasswordEnvName)
    Assert 'args start with run -d --rm' (($a[0..2] -join ' ') -ceq 'run -d --rm')
    Assert 'password passed as a bare variable name after -e' ($pw -gt 0 -and $a[$pw - 1] -ceq '-e')
    Assert 'no argument carries a value for the password variable' (-not ($a | Where-Object { $_ -match 'STATIONPASSWORD\s*=' }))
    Assert 'the secret parameter does not exist' (-not (Get-Command New-SimulatorDockerArgs).Parameters.ContainsKey('Secret') -and
        -not (Get-Command New-SimulatorDockerArgs).Parameters.ContainsKey('Password'))
    Assert 'label' ($joined -cmatch '--label chargeflow\.demo=traffic')
    Assert 'container name' ($joined -cmatch '--name chargeflow-demo-CF-002( |$)')
    Assert 'gateway url' ($a -ccontains 'CHARGEFLOW_SIMULATOR_GATEWAYURL=wss://h.example.com/ocpp')
    Assert 'one station' ($a -ccontains 'CHARGEFLOW_SIMULATOR_STATIONS=1')
    Assert 'first station index' ($a -ccontains 'CHARGEFLOW_SIMULATOR_FIRSTSTATIONINDEX=2')
    Assert 'dev profile' ($a -ccontains 'SPRING_PROFILES_ACTIVE=dev')
    Assert 'image is last' ($a[-1] -ceq 'chargeflow/station-simulator:azure-demo')
    Assert 'docker args refuse a bad host' (Throws { New-SimulatorDockerArgs -Host 'https://x.y' -Index 1 })
    Assert 'docker args refuse index 0' (Throws { New-SimulatorDockerArgs -Host 'x.y' -Index 0 })

    Assert 'build args' ((Get-BuildArgs) -join ' ' -ceq 'build -f docker/service.Dockerfile --build-arg MODULE=station-simulator --build-arg PORT=8081 -t chargeflow/station-simulator:azure-demo .')
    # docker build output must go to the host, not into Start-DemoTraffic's return value (the exit code).
    $scriptAst = [System.Management.Automation.Language.Parser]::ParseFile($PSCommandPath, [ref]$null, [ref]$null)
    $buildCalls = @($scriptAst.FindAll({
                param($n)
                $n -is [System.Management.Automation.Language.CommandAst] -and $n.GetCommandName() -ceq 'docker' -and
                $n.Extent.Text -cmatch 'Get-BuildArgs'
            }, $true))
    Assert 'docker build is called once' ($buildCalls.Count -eq 1)
    Assert 'docker build output is piped to Out-Host' (@($buildCalls | Where-Object {
                $p = $_.Parent
                $p -is [System.Management.Automation.Language.PipelineAst] -and $p.PipelineElements.Count -ge 2 -and
                $p.PipelineElements[-1].GetCommandName() -ceq 'Out-Host'
            }).Count -eq $buildCalls.Count)

    Assert 'credential url' ((Get-CredentialUrl 'h.example.com' 'CF-003') -ceq 'https://h.example.com/admin/stations/CF-003/credential')
    Assert 'dashboard url' ((Get-DashboardUrl 'h.example.com') -ceq 'https://h.example.com/')

    $masked = Hide-Secret 'x s3cr3t y czNjcjN0' @('s3cr3t', '', $null)
    Assert 'Hide-Secret removes the secret and its base64' (($masked -cnotmatch 's3cr3t') -and ($masked -cnotmatch 'czNjcjN0'))
    $ss = ConvertTo-SecureString 'plain-value' -AsPlainText -Force
    Assert 'SecureString round trip' ((ConvertTo-PlainText $ss) -ceq 'plain-value')
    $envName = 'CHARGEFLOW_DEMO_SELFTEST_' + [Guid]::NewGuid().ToString('N')
    [Environment]::SetEnvironmentVariable($envName, 'from-env')
    try {
        Assert 'secret from the environment' ((ConvertTo-PlainText (Resolve-Secret $null $envName)) -ceq 'from-env')
        Assert 'parameter wins over the environment' ((ConvertTo-PlainText (Resolve-Secret $ss $envName)) -ceq 'plain-value')
    } finally { [Environment]::SetEnvironmentVariable($envName, $null) }
    Assert 'no parameter, no environment -> null' ($null -eq (Resolve-Secret $null $envName))

    # StrictMode is on for the whole script: these must not throw "property 'Response' cannot be found".
    $netErr = [System.Management.Automation.ErrorRecord]::new(
        [System.Net.Http.HttpRequestException]::new('The SSL connection could not be established'), 'x',
        [System.Management.Automation.ErrorCategory]::ConnectionError, $null)
    Assert 'non-HTTP failure names class and message' ((Get-PutFailureDescription $netErr) -ceq 'HttpRequestException: The SSL connection could not be established')
    $cancelled = [System.Management.Automation.ErrorRecord]::new(
        [System.Threading.Tasks.TaskCanceledException]::new('timed out'), 'x', [System.Management.Automation.ErrorCategory]::OperationTimeout, $null)
    Assert 'timeout is described without a Response' ((Get-PutFailureDescription $cancelled) -cmatch '^TaskCanceledException: ')
    $http401 = [System.Management.Automation.ErrorRecord]::new(
        ([System.Exception]::new('x') | Add-Member Response ([pscustomobject]@{ StatusCode = [System.Net.HttpStatusCode]::Unauthorized }) -PassThru),
        'x', [System.Management.Automation.ErrorCategory]::InvalidOperation, $null)
    Assert 'HTTP 401 is described with its status' ((Get-PutFailureDescription $http401) -cmatch '^HTTP 401: ')
    $http500 = [System.Management.Automation.ErrorRecord]::new(
        ([System.Exception]::new('x') | Add-Member Response ([pscustomobject]@{ StatusCode = 500 }) -PassThru),
        'x', [System.Management.Automation.ErrorCategory]::InvalidOperation, $null)
    Assert 'HTTP 500 is described with its status' ((Get-PutFailureDescription $http500) -ceq 'HTTP 500')

    $codes = @($ExitCodes.Values)
    Assert 'exit codes are distinct' ((@($codes | Select-Object -Unique)).Count -eq $codes.Count)

    Write-Host ''
    if ($script:selfTestFailures -gt 0) {
        Write-Host "SELF-TEST FAILED: $($script:selfTestFailures) of $($script:selfTestCount) checks" -ForegroundColor Red
        return $false
    }
    Write-Host "SELF-TEST PASSED: $($script:selfTestCount) checks" -ForegroundColor Green
    return $true
}

if ($SelfTest) {
    if (Invoke-SelfTest) { exit $ExitCodes.Pass } else { exit $ExitCodes.SelfTest }
}

# ---- input ---------------------------------------------------------------------------------------

$problems = @()
if (-not $Stop -and -not (Test-HostName $HostName)) {
    $problems += "-Host must be the bare ingress host name, e.g. chargeflow-abc123.polandcentral.cloudapp.azure.com, no scheme, port or path (got '$HostName')"
}
$operatorS = Resolve-Secret $OperatorToken 'CHARGEFLOW_API_TOKEN'
if (-not $Stop -and -not $DryRun -and $null -eq $operatorS) {
    $problems += '-OperatorToken (or CHARGEFLOW_API_TOKEN) is required to register the station credentials'
}
if (-not $DryRun -and -not (Get-Command docker -ErrorAction SilentlyContinue)) {
    $problems += 'docker is not on PATH'
}
if ($problems) {
    $problems | ForEach-Object { Write-Host "error: $_" -ForegroundColor Red }
    exit $ExitCodes.Input
}

$root = Split-Path -Parent $PSScriptRoot
$stationIds = Get-DemoStationIds $Stations
$operatorPlain = ConvertTo-PlainText $operatorS
$knownSecrets = [System.Collections.Generic.List[string]]::new()
if ($operatorPlain) { $knownSecrets.Add($operatorPlain) }

function Format-Cmd([string[]] $CommandArgs) { return 'docker ' + ($CommandArgs -join ' ') }

# Every container of this script, running or not.
$listArgs = @('ps', '-a', '-q', '--filter', "label=$DemoLabel")

function Remove-DemoContainers {
    $ids = @(& docker @listArgs 2>$null)
    if ($LASTEXITCODE -ne 0) { Write-Host 'warning: could not list the demo containers' -ForegroundColor Yellow; return }
    $ids = @($ids | Where-Object { $_ })
    if ($ids.Count -eq 0) { Write-Host 'no demo containers to remove'; return }
    & docker rm -f @ids 2>&1 | Out-Null
    Write-Host "removed $($ids.Count) demo container(s)"
}

# ---- dry run ---------------------------------------------------------------------------------------

if ($DryRun) {
    Write-Host 'DRY RUN: no docker, no HTTP, no TLS handshake. Planned steps (secrets masked):' -ForegroundColor Yellow
    if ($Stop) {
        Write-Host ('  [1] ' + (Format-Cmd $listArgs) + '   then docker rm -f <ids>')
        exit $ExitCodes.Pass
    }
    Write-Host '  [1] docker version'
    Write-Host "  [2] TLS handshake to ${HostName}:443 (warns when the certificate is not trusted)"
    Write-Host ('  [3] ' + (Format-Cmd (Get-BuildArgs)) + "   (in $root)")
    Write-Host ('  [4] ' + (Format-Cmd $listArgs) + '   then docker rm -f <ids>   (leftovers of an earlier run)')
    foreach ($id in $stationIds) {
        $n = [int]$id.Substring(3)
        Write-Host ("  [5] PUT {0}`n        Authorization: Bearer ***   (response secret kept in memory only)" -f (Get-CredentialUrl $HostName $id))
        Write-Host ("  [6] {0}`n        {1}: inherited from this process's environment, value ***" -f (Format-Cmd (New-SimulatorDockerArgs -Host $HostName -Index $n)), $PasswordEnvName)
    }
    Write-Host "  [7] dashboard: $(Get-DashboardUrl $HostName)"
    Write-Host '  [8] wait until Ctrl+C, then docker rm -f of every container labelled chargeflow.demo=traffic'
    if ($SkipCertificateCheck) { Write-Host '  -SkipCertificateCheck would apply to the PUT only, not to the simulated stations.' }
    exit $ExitCodes.Pass
}

# ---- docker ------------------------------------------------------------------------------------------

& docker version --format '{{.Server.Version}}' *> $null
if ($LASTEXITCODE -ne 0) {
    Write-Host 'error: docker is not usable (is the Docker daemon running?)' -ForegroundColor Red
    exit $ExitCodes.Docker
}

if ($Stop) {
    Remove-DemoContainers
    exit $ExitCodes.Pass
}

# One TLS handshake: is the host certificate trusted by this machine? $true, $false or $null (no handshake).
function Test-TlsTrusted([string] $Name) {
    $client = [System.Net.Sockets.TcpClient]::new()
    try {
        if (-not $client.ConnectAsync($Name, 443).Wait([TimeSpan]::FromSeconds(10))) { return $null }
        $ssl = [System.Net.Security.SslStream]::new($client.GetStream(), $false)
        try {
            $ssl.AuthenticateAsClient($Name)
            return $true
        } catch [System.Security.Authentication.AuthenticationException] {
            return $false
        } finally { $ssl.Dispose() }
    } catch { return $null } finally { $client.Dispose() }
}

# Registers a credential per station and starts its container, then waits until Ctrl+C.
# Returns an exit code when something fails; the caller's finally removes the containers.
function Start-DemoTraffic {
    Remove-DemoContainers   # leftovers of an earlier run would clash with the container names

    Write-Host "==> building $ImageTag (docker/service.Dockerfile, MODULE=station-simulator, PORT=8081)"
    Push-Location $root
    try {
        # Out-Host: the build output must not become part of this function's return value (the exit
        # code). $LASTEXITCODE is still docker's: Out-Host is a cmdlet and does not set it.
        & docker @(Get-BuildArgs) | Out-Host
        $buildExit = $LASTEXITCODE
    } finally { Pop-Location }
    if ($buildExit -ne 0) {
        Write-Host "error: docker build failed (exit $buildExit)" -ForegroundColor Red
        return $ExitCodes.Build
    }

    foreach ($id in $stationIds) {
        $n = [int]$id.Substring(3)
        $secretPlain = $null
        try {
            $irm = @{
                Method               = 'Put'
                Uri                  = Get-CredentialUrl $HostName $id
                Headers              = @{ Authorization = "Bearer $operatorPlain" }
                TimeoutSec           = 30
                MaximumRedirection   = 0
                SkipCertificateCheck = [bool]$SkipCertificateCheck
            }
            try {
                $response = Invoke-RestMethod @irm
            } catch {
                $why = Hide-Secret (Get-PutFailureDescription $_) $knownSecrets
                Write-Host "error: registering the credential of $id failed: $why" -ForegroundColor Red
                return $ExitCodes.Register
            }
            $secretPlain = if ($response -and $response.PSObject.Properties['secret']) { [string]$response.secret } else { $null }
            if ([string]::IsNullOrEmpty($secretPlain)) {
                Write-Host "error: the credential response for $id has no secret" -ForegroundColor Red
                return $ExitCodes.Register
            }
            $knownSecrets.Add($secretPlain)
            Write-Host "registered a credential for $id"

            [Environment]::SetEnvironmentVariable($PasswordEnvName, $secretPlain)
            try {
                $out = & docker @(New-SimulatorDockerArgs -Host $HostName -Index $n) 2>&1
                $runExit = $LASTEXITCODE
            } finally {
                [Environment]::SetEnvironmentVariable($PasswordEnvName, $null)
            }
            if ($runExit -ne 0) {
                Write-Host ("error: starting the container of $id failed: " + (Hide-Secret ($out -join ' ') $knownSecrets)) -ForegroundColor Red
                return $ExitCodes.Run
            }
            Write-Host "started $(Get-ContainerName $id)"
        } finally {
            $secretPlain = $null
        }
    }

    Write-Host ''
    Write-Host "Dashboard: $(Get-DashboardUrl $HostName)"
    Write-Host 'Simulated stations are running; press Ctrl+C to stop and remove the containers.'
    $last = -1
    while ($true) {
        Start-Sleep -Seconds 10
        $running = @(& docker ps -q --filter "label=$DemoLabel" --filter status=running 2>$null | Where-Object { $_ }).Count
        if ($running -ne $last) {
            Write-Host ("{0:HH:mm:ss} {1} of {2} container(s) running" -f (Get-Date), $running, $stationIds.Count)
            $last = $running
        }
    }
}

Write-Host "==> ChargeFlow demo traffic against https://$HostName ($($stationIds.Count) station(s): $($stationIds -join ', '))"
Write-Host "Dashboard: $(Get-DashboardUrl $HostName)"
$trusted = Test-TlsTrusted $HostName
if ($trusted -eq $false) {
    Write-Host "warning: the TLS certificate of $HostName is not trusted (Let's Encrypt staging?)." -ForegroundColor Yellow
    Write-Host '         -SkipCertificateCheck only affects the PUT of the credentials. The simulated stations run' -ForegroundColor Yellow
    Write-Host '         in containers and need a trusted (production) certificate, otherwise they cannot connect.' -ForegroundColor Yellow
} elseif ($null -eq $trusted) {
    Write-Host "warning: could not complete a TLS handshake with ${HostName}:443 (host unreachable?)" -ForegroundColor Yellow
}

$exitCode = $ExitCodes.Pass
try {
    $exitCode = Start-DemoTraffic
} finally {
    [Environment]::SetEnvironmentVariable($PasswordEnvName, $null)
    Write-Host ''
    Write-Host '==> stopping: removing the demo containers'
    Remove-DemoContainers
}
exit $exitCode
