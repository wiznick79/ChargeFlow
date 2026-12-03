#Requires -Version 7.4

<#
.SYNOPSIS
    Smoke test of ChargeFlow on Azure through its public host: one real OCPP station session over
    wss:// with Basic auth, then the CDR, OCPI and anomaly read sides and the exposure rules.

.DESCRIPTION
    Runs against the ingress host printed by `terraform output ingress_host` in deploy/terraform/addons
    (docs/azure.md, step "Smoke test"). It never talks to the Kubernetes or Azure APIs. Needs pwsh 7.4+ (.NET 8; the handshake check
    reads ClientWebSocket.HttpStatusCode with ClientWebSocketOptions.CollectHttpResponseDetails, which
    are new in .NET 7, so PowerShell 7.2 on .NET 6 cannot run it)
    and Docker (k6 runs in the grafana/k6 image pinned by scripts/load-test.ps1); works on Windows,
    Linux and macOS.

    Assertions, in the order they run (each has its own exit code):
      15  /actuator/health and /actuator/prometheus are NOT reachable through the ingress (no 2xx)
      16  GET /api/stations without a token is 401
      17  the OCPP WebSocket handshake to /ocpp/<StationId> without Basic auth, and with a wrong
          secret, is rejected with 401
      18  the dashboard files are served without a token: GET /, /index.html, /app.js and /style.css
          are 200, and / contains <title>ChargeFlow</title>
      19  the read-only demo token (-DemoToken, only when given, else one SKIP line): GET /api/stations
          is 200; PUT /admin/stations/<StationId>/credential (no body) is 401, because session-service
          does not know the demo token at all (401, not 403)
      10  baseline: GET /api/cdrs?stationId=<id>&size=1 (Bearer operator token) answers 200 and, with
          -OcpiToken, GET /ocpi/cpo/2.2.1/cdrs?limit=1 (Token <base64>) answers 200 with status_code 1000
      11  k6 (load/k6/ocpp-sessions.js) runs ONE station <StationId> with ONE session on card <IdTag>
          over wss://<host>/ocpp, Authorization: Basic base64(<StationId>:<secret>); k6 must exit 0
      12  /api/cdrs `totalItems` for the station rose by exactly one (polled up to -TimeoutSeconds)
      13  OCPI `X-Total-Count` rose by exactly one, or by at least one with -SimulatorRunning (the
          simulator's CDRs for other stations count too); skipped with a note when -OcpiToken is not
          given; the station needs a row in ocpi.station_location, which the dev seed has for CF-001..CF-004
      14  /api/anomalies has no finding for the smoke session (after -AnomalyGraceSeconds)
    The exposure checks (15-17) all run even when one fails; a failed baseline or k6 run skips the
    checks that depend on it. Exit code: 0 when everything passed, otherwise the code of the FIRST
    failed assertion in the order above; 2 for missing or invalid input (before any request), 3 when
    -SelfTest fails.

    Secrets are never echoed, logged or put on a command line: pass them as SecureString
    (`-StationSecret (Read-Host -AsSecureString 'station secret')`) or through the environment
    variables CHARGEFLOW_STATION_SECRET, CHARGEFLOW_API_TOKEN, CHARGEFLOW_OCPI_TOKEN and (optional,
    -DemoToken) CHARGEFLOW_DEMO_TOKEN. The station
    secret reaches the k6 container as an inherited environment variable (`docker run -e
    STATION_PASSWORD`, no value on the command line) and is removed from this process afterwards.

    -DryRun prints every planned request and the docker command with secrets masked and sends nothing
    (secrets may be missing then). -SelfTest unit-tests the pure helpers (header building, URL
    building, masking, host validation) without network or Docker.

    Smoke station: CF-004 with card CARD-004 (the default -IdTag). With the in-cluster simulator
    running (deploy/helm simulator.enabled), it owns CF-001..CF-003 and CARD-001..CARD-003, so run the
    smoke on CF-004 and pass -SimulatorRunning. Check 12 (per station) stays exact either way.

    The smoke adds one real session and CDR on the station and card it uses; a card with a monthly
    limit is charged for it. With Let's Encrypt staging the certificate is untrusted: pass
    -SkipCertificateCheck (also passed to k6 as --insecure-skip-tls-verify) until production is on.

.EXAMPLE
    pwsh scripts/azure-smoke.ps1 -SelfTest
.EXAMPLE
    pwsh scripts/azure-smoke.ps1 -Host chargeflow-abc123.westeurope.cloudapp.azure.com -StationId CF-004 -DryRun
.EXAMPLE
    $s = Read-Host -AsSecureString 'station secret'; $t = Read-Host -AsSecureString 'operator token'
    $o = Read-Host -AsSecureString 'OCPI token'
    pwsh scripts/azure-smoke.ps1 -Host <ingress_host> -StationId CF-004 -StationSecret $s -SimulatorRunning -ApiToken $t -OcpiToken $o
#>
[CmdletBinding()]
param(
    # $Host is a PowerShell automatic variable, so the parameter is HostName with the alias -Host.
    [Alias('Host')]
    [string] $HostName = '',
    [string] $StationId = '',
    [SecureString] $StationSecret,
    [SecureString] $ApiToken,
    [SecureString] $OcpiToken,
    [SecureString] $DemoToken,
    [string] $IdTag = 'CARD-004',
    [string] $K6Image = 'grafana/k6:2.4.0',
    [ValidateRange(10, 3600)]
    [int] $TimeoutSeconds = 120,
    [ValidateRange(0, 600)]
    [int] $AnomalyGraceSeconds = 15,
    # p95 of the OCPP call round trip from this machine through the internet to the gateway.
    [ValidateRange(100, 60000)]
    [int] $RttP95Ms = 2000,
    [switch] $SkipCertificateCheck,
    # The in-cluster simulator is running: it adds CDRs for other stations, so check 13 tolerates them.
    [switch] $SimulatorRunning,
    [switch] $DryRun,
    [switch] $SelfTest
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

$ExitCodes = [ordered]@{
    Pass           = 0
    Input          = 2
    SelfTest       = 3
    Baseline       = 10
    K6             = 11
    ApiCdrCount    = 12
    OcpiCdrCount   = 13
    Anomaly        = 14
    Actuator       = 15
    Unauthorized   = 16
    WebSocketAuth  = 17
    Dashboard      = 18
    DemoToken      = 19
}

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

# OCPP security profile 1: username = station id, password = station secret (ADR 0010).
function Get-BasicAuthorization([string] $User, [string] $Password) {
    if ($User.Contains(':')) { throw 'a Basic auth user name must not contain ":"' }
    return 'Basic ' + (ConvertTo-Base64Utf8 "${User}:${Password}")
}

# OCPI 2.2.1: Authorization: Token <base64 of the token> (ADR 0012).
function Get-OcpiAuthorization([string] $Token) {
    return 'Token ' + (ConvertTo-Base64Utf8 $Token)
}

function Get-BearerAuthorization([string] $Token) {
    return "Bearer $Token"
}

# Keeps the scheme of an Authorization value and hides the credential.
function Format-MaskedAuthorization([string] $Value) {
    if ([string]::IsNullOrEmpty($Value)) { return '(none)' }
    $scheme = ($Value -split ' ', 2)[0]
    return "$scheme ***"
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

# Same rule as session-service's PUT /admin/stations/{stationId}/credential.
function Test-StationId([string] $Id) {
    return $Id -cmatch '^[A-Za-z0-9._-]{1,64}$'
}

function New-HttpsUrl([string] $HostName, [string] $Path, [System.Collections.IDictionary] $Query) {
    if (-not (Test-HostName $HostName)) { throw "not a host name: $HostName" }
    if (-not $Path.StartsWith('/')) { throw "path must start with /: $Path" }
    $url = "https://$HostName$Path"
    if ($Query -and $Query.Count -gt 0) {
        $pairs = foreach ($k in $Query.Keys) {
            [Uri]::EscapeDataString([string]$k) + '=' + [Uri]::EscapeDataString([string]$Query[$k])
        }
        $url += '?' + ($pairs -join '&')
    }
    return $url
}

function New-OcppUrl([string] $HostName, [string] $Station) {
    if (-not (Test-HostName $HostName)) { throw "not a host name: $HostName" }
    if (-not $Station) { return "wss://$HostName/ocpp" }
    return "wss://$HostName/ocpp/" + [Uri]::EscapeDataString($Station)
}

# Case-insensitive first value of a response header, or $null.
function Get-HeaderValue($Headers, [string] $Name) {
    if ($null -eq $Headers) { return $null }
    foreach ($key in $Headers.Keys) {
        if ([string]::Equals($key, $Name, [StringComparison]::OrdinalIgnoreCase)) {
            $v = $Headers[$key]
            if ($v -is [array] -or $v -is [System.Collections.Generic.IEnumerable[string]]) { return @($v)[0] }
            return [string]$v
        }
    }
    return $null
}

# A response body as JSON, or $null when it is empty or not JSON (an HTML error page from the ingress).
function ConvertFrom-JsonOrNull([string] $Body) {
    if ([string]::IsNullOrWhiteSpace($Body)) { return $null }
    try { return ($Body | ConvertFrom-Json -ErrorAction Stop) } catch { return $null }
}

# A property of a parsed JSON object, or $null (StrictMode-safe for missing properties and non-objects).
function Get-JsonProperty($Object, [string] $Name) {
    if ($null -eq $Object -or $Object -isnot [System.Management.Automation.PSCustomObject]) { return $null }
    $p = $Object.PSObject.Properties[$Name]
    if ($null -eq $p) { return $null }
    return $p.Value
}

# A non-negative integer count from a JSON body (e.g. totalItems), or $null.
function Get-JsonCount([string] $Body, [string] $Name) {
    $v = Get-JsonProperty (ConvertFrom-JsonOrNull $Body) $Name
    if ($null -eq $v -or [string]$v -notmatch '^\d+$') { return $null }
    return [long]$v
}

function Test-RoseByOne($Before, $After) {
    $a = 0L; $b = 0L
    return [long]::TryParse("$After", [ref]$a) -and [long]::TryParse("$Before", [ref]$b) -and ($a -eq $b + 1)
}

# For the global OCPI count while the in-cluster simulator also produces CDRs.
function Test-RoseAtLeastOne($Before, $After) {
    $a = 0L; $b = 0L
    return [long]::TryParse("$After", [ref]$a) -and [long]::TryParse("$Before", [ref]$b) -and ($a -ge $b + 1)
}

# The -DryRun plan line of check 13.
function Get-OcpiPlanLine([string] $Url, [bool] $HasToken, [bool] $Relaxed) {
    $expect = if ($Relaxed) { 'X-Total-Count rose by at least one (simulator running: other CDRs may be included)' } else { 'X-Total-Count = baseline + 1' }
    return ('  [13] GET {0}; {1}; Authorization: {2}' -f $Url, $expect, $(if ($HasToken) { 'Token ***' } else { '(skipped)' }))
}

function Format-UtcIso([DateTimeOffset] $At) {
    return $At.UtcDateTime.ToString('yyyy-MM-ddTHH:mm:ssZ', [Globalization.CultureInfo]::InvariantCulture)
}

# True when the body is the ChargeFlow dashboard page (its <title>).
function Test-DashboardBody([string] $Body) {
    if ([string]::IsNullOrEmpty($Body)) { return $false }
    return $Body.Contains('<title>ChargeFlow</title>')
}

# Every URL the smoke touches, built from the validated host and station id.
function Get-SmokeUrls([string] $HostName, [string] $Station) {
    return [ordered]@{
        actuatorHealth  = New-HttpsUrl $HostName '/actuator/health' $null
        actuatorProm    = New-HttpsUrl $HostName '/actuator/prometheus' $null
        root            = New-HttpsUrl $HostName '/' $null
        index           = New-HttpsUrl $HostName '/index.html' $null
        appJs           = New-HttpsUrl $HostName '/app.js' $null
        styleCss        = New-HttpsUrl $HostName '/style.css' $null
        stations        = New-HttpsUrl $HostName '/api/stations' $null
        cdrs            = New-HttpsUrl $HostName '/api/cdrs' ([ordered]@{ stationId = $Station; size = 1 })
        ocpiCdrs        = New-HttpsUrl $HostName '/ocpi/cpo/2.2.1/cdrs' ([ordered]@{ limit = 1 })
        adminCredential = New-HttpsUrl $HostName ('/admin/stations/' + [Uri]::EscapeDataString($Station) + '/credential') $null
        ocppStation     = New-OcppUrl $HostName $Station
        ocppBase        = New-OcppUrl $HostName ''
    }
}

# ---- self-test ---------------------------------------------------------------------------------------

function Invoke-SelfTest {
    function Assert([string] $Name, [bool] $Condition) {
        $script:selfTestCount++
        if ($Condition) { Write-Host "ok    $Name" }
        else { Write-Host "FAIL  $Name" -ForegroundColor Red; $script:selfTestFailures++ }
    }
    $script:selfTestCount = 0
    $script:selfTestFailures = 0

    # Basic: the same vector the k6 handshake was checked against (Authorization: Basic Q0Yt...)
    Assert 'Basic auth of CF-001:test-secret' ((Get-BasicAuthorization 'CF-001' 'test-secret') -ceq 'Basic Q0YtMDAxOnRlc3Qtc2VjcmV0')
    Assert 'Basic auth is UTF-8 base64' ((Get-BasicAuthorization 'CF-002' 'pä') -ceq ('Basic ' + [Convert]::ToBase64String([byte[]](0x43,0x46,0x2D,0x30,0x30,0x32,0x3A,0x70,0xC3,0xA4))))
    $threw = $false; try { Get-BasicAuthorization 'a:b' 'x' | Out-Null } catch { $threw = $true }
    Assert 'Basic auth rejects a user name with a colon' $threw
    Assert 'OCPI token header is Token + base64' ((Get-OcpiAuthorization 'abc') -ceq 'Token YWJj')
    Assert 'OCPI token of a 43-char base64url token' ((Get-OcpiAuthorization 'q83vEi-_AbCdEfGhIjKlMnOpQrStUvWxYz0123456789') -ceq ('Token ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('q83vEi-_AbCdEfGhIjKlMnOpQrStUvWxYz0123456789'))))
    Assert 'Bearer header' ((Get-BearerAuthorization 't0k') -ceq 'Bearer t0k')

    Assert 'mask keeps the scheme' ((Format-MaskedAuthorization 'Bearer abc.def') -ceq 'Bearer ***')
    Assert 'mask of a Basic value' ((Format-MaskedAuthorization (Get-BasicAuthorization 'CF-001' 's')) -ceq 'Basic ***')
    Assert 'mask of nothing' ((Format-MaskedAuthorization '') -ceq '(none)')
    $masked = Hide-Secret 'token=s3cr3t basic=czNjcjN0 other=x' @('s3cr3t', '', $null)
    Assert 'Hide-Secret removes the secret and its base64' (($masked -cnotmatch 's3cr3t') -and ($masked -cnotmatch 'czNjcjN0') -and ($masked -cmatch 'other=x'))

    $ss = ConvertTo-SecureString 'plain-value' -AsPlainText -Force
    Assert 'SecureString round trip' ((ConvertTo-PlainText $ss) -ceq 'plain-value')
    $envName = 'CHARGEFLOW_SMOKE_SELFTEST_' + [Guid]::NewGuid().ToString('N')
    [Environment]::SetEnvironmentVariable($envName, 'from-env')
    try {
        Assert 'secret from the environment' ((ConvertTo-PlainText (Resolve-Secret $null $envName)) -ceq 'from-env')
        Assert 'parameter wins over the environment' ((ConvertTo-PlainText (Resolve-Secret $ss $envName)) -ceq 'plain-value')
    } finally { [Environment]::SetEnvironmentVariable($envName, $null) }
    Assert 'no parameter, no environment -> null' ($null -eq (Resolve-Secret $null $envName))

    foreach ($ok in 'chargeflow-abc123.westeurope.cloudapp.azure.com', 'a.b') {
        Assert "host accepted: $ok" (Test-HostName $ok)
    }
    foreach ($bad in 'https://a.b', 'a.b/ocpp', 'a.b:443', 'localhost', '-a.b', 'a.b.', 'user@a.b', '', 'A B.c') {
        Assert "host rejected: '$bad'" (-not (Test-HostName $bad))
    }
    Assert 'station id CF-001 accepted' (Test-StationId 'CF-001')
    Assert 'station id with a slash rejected' (-not (Test-StationId 'CF/001'))

    Assert 'URL without query' ((New-HttpsUrl 'h.example.com' '/api/stations' $null) -ceq 'https://h.example.com/api/stations')
    Assert 'URL with escaped query' ((New-HttpsUrl 'h.example.com' '/api/anomalies' ([ordered]@{ from = '2026-12-01T00:00:00Z'; size = 100 })) -ceq 'https://h.example.com/api/anomalies?from=2026-12-01T00%3A00%3A00Z&size=100')
    Assert 'URL query keeps order' ((New-HttpsUrl 'h.example.com' '/api/cdrs' ([ordered]@{ stationId = 'CF-001'; size = 1 })) -ceq 'https://h.example.com/api/cdrs?stationId=CF-001&size=1')
    $threw = $false; try { New-HttpsUrl 'https://h' '/x' $null | Out-Null } catch { $threw = $true }
    Assert 'URL refuses a host with a scheme' $threw
    Assert 'OCPP base URL' ((New-OcppUrl 'h.example.com' '') -ceq 'wss://h.example.com/ocpp')
    Assert 'OCPP station URL' ((New-OcppUrl 'h.example.com' 'CF-001') -ceq 'wss://h.example.com/ocpp/CF-001')

    $headers = [System.Collections.Generic.Dictionary[string, string[]]]::new([StringComparer]::Ordinal)
    $headers['X-Total-Count'] = [string[]]@('42')
    Assert 'header lookup ignores case' ((Get-HeaderValue $headers 'x-total-count') -ceq '42')
    Assert 'missing header is null' ($null -eq (Get-HeaderValue $headers 'X-Limit'))

    Assert 'JSON count read' ((Get-JsonCount '{"items":[],"totalItems":12}' 'totalItems') -eq 12)
    Assert 'HTML body is no JSON' ($null -eq (ConvertFrom-JsonOrNull '<html><body>502 Bad Gateway</body></html>'))
    Assert 'HTML body gives no count' ($null -eq (Get-JsonCount '<html>502</html>' 'totalItems'))
    Assert 'empty body gives no count' ($null -eq (Get-JsonCount '' 'totalItems'))
    Assert 'missing property gives no count' ($null -eq (Get-JsonCount '{"page":0}' 'totalItems'))
    Assert 'non-numeric count rejected' ($null -eq (Get-JsonCount '{"totalItems":"x"}' 'totalItems'))
    Assert 'JSON array is not an object' ($null -eq (Get-JsonProperty (ConvertFrom-JsonOrNull '[1,2]') 'items'))
    $empty = ConvertFrom-JsonOrNull '{"items":[],"totalItems":0}'
    Assert 'empty items list has no entries' (@(Get-JsonProperty $empty 'items' | Where-Object { $_ }).Count -eq 0)
    $one = ConvertFrom-JsonOrNull '{"items":[{"sessionId":"s-1","rule":"R"}],"totalItems":1}'
    Assert 'first item of a one-item list' ((Get-JsonProperty (@(Get-JsonProperty $one 'items') | Select-Object -First 1) 'sessionId') -eq 's-1')
    $two = ConvertFrom-JsonOrNull '{"items":[{"sessionId":"a"},{"sessionId":"b"}]}'
    Assert 'items of a two-item list' (((@(Get-JsonProperty $two 'items') | ForEach-Object { Get-JsonProperty $_ 'sessionId' }) -join ',') -eq 'a,b')
    Assert 'nested property read' ((Get-JsonProperty (ConvertFrom-JsonOrNull '{"status_code":1000}') 'status_code') -eq 1000)

    Assert 'rose by one' (Test-RoseByOne 4 5)
    Assert 'rose by two is not by one' (-not (Test-RoseByOne 4 6))
    Assert 'unchanged is not by one' (-not (Test-RoseByOne 4 4))
    Assert 'unknown baseline is not by one' (-not (Test-RoseByOne $null 1))
    Assert 'at least one: unchanged is false' (-not (Test-RoseAtLeastOne 5 5))
    Assert 'at least one: plus one is true' (Test-RoseAtLeastOne 5 6)
    Assert 'at least one: plus four is true' (Test-RoseAtLeastOne 5 9)
    Assert 'at least one: unknown baseline is false' (-not (Test-RoseAtLeastOne $null 6))
    Assert 'at least one: unknown result is false' (-not (Test-RoseAtLeastOne 5 $null))
    Assert 'by one: non-numeric result is false, not an exception' (-not (Test-RoseByOne 4 'abc'))
    Assert 'at least one: non-numeric result is false, not an exception' (-not (Test-RoseAtLeastOne 5 ''))
    Assert 'plan line for check 13 is exact by default' ((Get-OcpiPlanLine 'https://h/x' $true $false) -cmatch 'baseline \+ 1;')
    Assert 'plan line for check 13 is relaxed with the simulator' ((Get-OcpiPlanLine 'https://h/x' $true $true) -cmatch 'at least one')
    $idTagParam = [System.Management.Automation.Language.Parser]::ParseFile($PSCommandPath, [ref]$null, [ref]$null).ParamBlock.Parameters | Where-Object { $_.Name.VariablePath.UserPath -eq 'IdTag' }
    Assert 'default IdTag is CARD-004' ($idTagParam.DefaultValue.Value -ceq 'CARD-004')
    Assert 'UTC ISO format' ((Format-UtcIso ([DateTimeOffset]::new(2026, 12, 1, 1, 2, 3, [TimeSpan]::FromHours(1)))) -ceq '2026-12-01T00:02:03Z')

    $codes = @($ExitCodes.Values)
    Assert 'exit codes are distinct' ((@($codes | Select-Object -Unique)).Count -eq $codes.Count)
    Assert 'exit code Dashboard is 18' ($ExitCodes.Dashboard -eq 18)
    Assert 'exit code DemoToken is 19' ($ExitCodes.DemoToken -eq 19)

    Assert 'dashboard body with the title' (Test-DashboardBody '<!doctype html><html><head><title>ChargeFlow</title></head></html>')
    Assert 'dashboard body without the title' (-not (Test-DashboardBody '<html><head><title>Other</title></head></html>'))
    Assert 'empty body is no dashboard' (-not (Test-DashboardBody ''))
    Assert 'null body is no dashboard' (-not (Test-DashboardBody $null))

    $u = Get-SmokeUrls 'h.example.com' 'CF-001'
    Assert 'url root' ($u.root -ceq 'https://h.example.com/')
    Assert 'url index' ($u.index -ceq 'https://h.example.com/index.html')
    Assert 'url appJs' ($u.appJs -ceq 'https://h.example.com/app.js')
    Assert 'url styleCss' ($u.styleCss -ceq 'https://h.example.com/style.css')
    Assert 'url adminCredential' ($u.adminCredential -ceq 'https://h.example.com/admin/stations/CF-001/credential')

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
if (-not (Test-HostName $HostName)) { $problems += "-Host must be the bare ingress host name, e.g. chargeflow-abc123.westeurope.cloudapp.azure.com (got '$HostName')" }
if (-not (Test-StationId $StationId)) { $problems += "-StationId must be 1-64 letters, digits, '.', '_' or '-' (got '$StationId')" }
if ($IdTag -cnotmatch '^[A-Za-z0-9._:-]{1,20}$') { $problems += "-IdTag must be an OCPP idTag of 1-20 characters (got '$IdTag')" }
$stationSecretS = Resolve-Secret $StationSecret 'CHARGEFLOW_STATION_SECRET'
$apiTokenS = Resolve-Secret $ApiToken 'CHARGEFLOW_API_TOKEN'
$ocpiTokenS = Resolve-Secret $OcpiToken 'CHARGEFLOW_OCPI_TOKEN'
$demoTokenS = Resolve-Secret $DemoToken 'CHARGEFLOW_DEMO_TOKEN'
if (-not $DryRun) {
    if ($null -eq $stationSecretS) { $problems += '-StationSecret (or CHARGEFLOW_STATION_SECRET) is required' }
    if ($null -eq $apiTokenS) { $problems += '-ApiToken (or CHARGEFLOW_API_TOKEN) is required' }
    if (-not (Get-Command docker -ErrorAction SilentlyContinue)) { $problems += 'docker is not on PATH (k6 runs in a container)' }
}
if ($problems) {
    $problems | ForEach-Object { Write-Host "error: $_" -ForegroundColor Red }
    exit $ExitCodes.Input
}

$stationSecretPlain = ConvertTo-PlainText $stationSecretS
$apiTokenPlain = ConvertTo-PlainText $apiTokenS
$ocpiTokenPlain = ConvertTo-PlainText $ocpiTokenS
$demoTokenPlain = ConvertTo-PlainText $demoTokenS
$allSecrets = @($stationSecretPlain, $apiTokenPlain, $ocpiTokenPlain, $demoTokenPlain)

$bearer = if ($apiTokenPlain) { Get-BearerAuthorization $apiTokenPlain } else { 'Bearer <operator token>' }
$demoBearer = if ($demoTokenPlain) { Get-BearerAuthorization $demoTokenPlain } else { $null }
$ocpiAuth = if ($ocpiTokenPlain) { Get-OcpiAuthorization $ocpiTokenPlain } else { $null }
$wrongBasic = Get-BasicAuthorization $StationId ('wrong-' + [Guid]::NewGuid().ToString('N'))

$urls = Get-SmokeUrls $HostName $StationId

$root = Split-Path -Parent $PSScriptRoot
$k6Name = 'chargeflow-azure-smoke-' + [DateTimeOffset]::UtcNow.ToString('yyyyMMddHHmmss')
$k6Env = [ordered]@{
    GATEWAY_URL   = $urls.ocppBase
    STATIONS      = '1'
    STATION_ID    = $StationId
    ID_TAG        = $IdTag
    MAX_SESSIONS  = '1'
    RAMP_SECONDS  = '1'
    HOLD_SECONDS  = '25'
    RTT_P95_MS    = [string]$RttP95Ms
}
$k6Args = @('run', '--rm', '--name', $k6Name, '-e', 'STATION_PASSWORD', '-v', "${root}/load:/load", $K6Image,
    'run', '--no-usage-report')
if ($SkipCertificateCheck) { $k6Args += '--insecure-skip-tls-verify' }
foreach ($k in $k6Env.Keys) { $k6Args += @('-e', "$k=$($k6Env[$k])") }
$k6Args += '/load/k6/ocpp-sessions.js'

if ($DryRun) {
    Write-Host 'DRY RUN: nothing is sent. Planned requests (secrets masked):' -ForegroundColor Yellow
    $planned = @(
        @('15', 'GET', $urls.actuatorHealth, '(none)', 'expect: not 2xx (no ingress route)'),
        @('15', 'GET', $urls.actuatorProm, '(none)', 'expect: not 2xx'),
        @('16', 'GET', $urls.stations, '(none)', 'expect: 401'),
        @('17', 'WS ', $urls.ocppStation, '(none), subprotocol ocpp1.6', 'expect: handshake 401'),
        @('17', 'WS ', $urls.ocppStation, 'Basic *** (wrong secret)', 'expect: handshake 401'),
        @('18', 'GET', $urls.root, '(none)', 'expect: 200 and <title>ChargeFlow</title> in the body'),
        @('18', 'GET', $urls.index, '(none)', 'expect: 200'),
        @('18', 'GET', $urls.appJs, '(none)', 'expect: 200'),
        @('18', 'GET', $urls.styleCss, '(none)', 'expect: 200'),
        @('19', 'GET', $urls.stations, $(if ($demoBearer) { Format-MaskedAuthorization $demoBearer } else { '(skipped: no -DemoToken)' }), 'expect: 200 (read-only demo token)'),
        @('19', 'PUT', $urls.adminCredential, $(if ($demoBearer) { Format-MaskedAuthorization $demoBearer } else { '(skipped: no -DemoToken)' }), 'expect: 401, no body'),
        @('10', 'GET', $urls.cdrs, (Format-MaskedAuthorization $bearer), 'baseline totalItems'),
        @('10', 'GET', $urls.ocpiCdrs, $(if ($ocpiAuth) { 'Token ***' } else { '(skipped: no -OcpiToken)' }), 'baseline X-Total-Count')
    )
    foreach ($p in $planned) { Write-Host ("  [{0}] {1} {2}`n        Authorization: {3}; {4}" -f $p[0], $p[1], $p[2], $p[3], $p[4]) }
    Write-Host ("  [11] docker " + ($k6Args -join ' '))
    Write-Host ("        STATION_PASSWORD: inherited from this process's environment ({0}); handshake Authorization: Basic ***" -f $(if ($stationSecretPlain) { 'set, ***' } else { 'not set' }))
    Write-Host ("  [12] GET {0} until totalItems = baseline + 1 (every 3 s, up to {1} s); Authorization: {2}" -f $urls.cdrs, $TimeoutSeconds, (Format-MaskedAuthorization $bearer))
    Write-Host (Get-OcpiPlanLine $urls.ocpiCdrs ([bool]$ocpiAuth) ([bool]$SimulatorRunning))
    Write-Host ("  [14] wait {0} s, GET https://{1}/api/anomalies?from=<smoke start - 60 s, UTC ISO-8601>&size=100; no item with the smoke session's sessionId; Authorization: {2}" -f $AnomalyGraceSeconds, $HostName, (Format-MaskedAuthorization $bearer))
    if ($SkipCertificateCheck) { Write-Host '  TLS certificate checks are skipped (-SkipCertificateCheck).' }
    exit $ExitCodes.Pass
}

# ---- network helpers -------------------------------------------------------------------------------

$trustAll = $null
if ($SkipCertificateCheck) {
    # A compiled delegate: a script block as a certificate callback can run on a thread without a runspace.
    Add-Type -TypeDefinition @'
public static class ChargeFlowSmokeTls {
    public static bool AcceptAny(object sender, System.Security.Cryptography.X509Certificates.X509Certificate certificate,
        System.Security.Cryptography.X509Certificates.X509Chain chain, System.Net.Security.SslPolicyErrors errors) { return true; }
}
'@
    $trustAll = [System.Net.Security.RemoteCertificateValidationCallback] [ChargeFlowSmokeTls]::AcceptAny
}

# One HttpClient for every request: redirects are NOT followed (a 3xx is an answer, not a hop to
# somewhere else with our Authorization header), 30 s timeout, optional trust-all for LE staging.
function New-SmokeHttpClient($TrustAll) {
    $handler = [System.Net.Http.SocketsHttpHandler]::new()
    $handler.AllowAutoRedirect = $false
    if ($TrustAll) { $handler.SslOptions.RemoteCertificateValidationCallback = $TrustAll }
    $client = [System.Net.Http.HttpClient]::new($handler)
    $client.Timeout = [TimeSpan]::FromSeconds(30)
    return $client
}
$http = New-SmokeHttpClient $trustAll

# GET (or the given method, never with a body); returns Status (0 = no HTTP answer), Headers
# (case-insensitive dictionary), Body, Error.
function Invoke-SmokeRequest([string] $Url, [string] $Authorization, [string] $Method = 'GET') {
    $request = [System.Net.Http.HttpRequestMessage]::new([System.Net.Http.HttpMethod]::new($Method), $Url)
    try {
        if ($Authorization) { $null = $request.Headers.TryAddWithoutValidation('Authorization', $Authorization) }
        $response = $http.SendAsync($request).GetAwaiter().GetResult()
        try {
            $headers = [System.Collections.Generic.Dictionary[string, string[]]]::new([StringComparer]::OrdinalIgnoreCase)
            foreach ($h in @($response.Headers) + @($response.Content.Headers)) { $headers[$h.Key] = [string[]]@($h.Value) }
            $body = $response.Content.ReadAsStringAsync().GetAwaiter().GetResult()
            return [pscustomobject]@{ Status = [int]$response.StatusCode; Headers = $headers; Body = $body; Error = $null }
        } finally { $response.Dispose() }
    } catch {
        $e = $_.Exception
        while ($e.InnerException) { $e = $e.InnerException }
        return [pscustomobject]@{ Status = 0; Headers = $null; Body = $null; Error = (Hide-Secret $e.Message $allSecrets) }
    } finally { $request.Dispose() }
}

function Get-StatusText($Response) {
    if ($Response.Status -eq 0) { return "no response ($($Response.Error))" }
    return "HTTP $($Response.Status)"
}

# Opens the OCPP WebSocket handshake; returns the HTTP status (101 when it was accepted) or 0.
function Get-HandshakeStatus([string] $Url, [string] $Authorization) {
    $ws = [System.Net.WebSockets.ClientWebSocket]::new()
    $cts = [Threading.CancellationTokenSource]::new([TimeSpan]::FromSeconds(30))
    try {
        $ws.Options.AddSubProtocol('ocpp1.6')
        $ws.Options.CollectHttpResponseDetails = $true
        if ($Authorization) { $ws.Options.SetRequestHeader('Authorization', $Authorization) }
        if ($trustAll) { $ws.Options.RemoteCertificateValidationCallback = $trustAll }
        try {
            $null = $ws.ConnectAsync([Uri]$Url, $cts.Token).GetAwaiter().GetResult()
        } catch {
            # expected for a rejected handshake; the status is in HttpStatusCode
        }
        if ($ws.State -eq [System.Net.WebSockets.WebSocketState]::Open) {
            try { $null = $ws.CloseAsync([System.Net.WebSockets.WebSocketCloseStatus]::NormalClosure, 'smoke', [Threading.CancellationToken]::None).GetAwaiter().GetResult() } catch { }
            return 101
        }
        return [int]$ws.HttpStatusCode
    } finally {
        $ws.Dispose()
        $cts.Dispose()
    }
}

$results = [System.Collections.Generic.List[object]]::new()
function Add-Result([string] $Code, [string] $Name, [string] $Outcome, [string] $Detail) {
    $results.Add([pscustomobject]@{ Code = $Code; Check = $Name; Result = $Outcome; Detail = $Detail })
    $color = switch ($Outcome) { 'PASS' { 'Green' } 'FAIL' { 'Red' } default { 'Yellow' } }
    Write-Host ("[{0}] {1}: {2} - {3}" -f $Code, $Outcome, $Name, $Detail) -ForegroundColor $color
}
$firstFailure = $null
function Register-Failure([int] $Code) {
    if ($null -eq $script:firstFailure) { $script:firstFailure = $Code }
}

Write-Host "==> ChargeFlow Azure smoke against https://$HostName (station $StationId, card $IdTag)"

# ---- 15: actuator not exposed -----------------------------------------------------------------------
foreach ($u in $urls.actuatorHealth, $urls.actuatorProm) {
    $r = Invoke-SmokeRequest $u $null
    if ($r.Status -ge 200 -and $r.Status -lt 300) {
        Add-Result 15 "$u not reachable" 'FAIL' "$(Get-StatusText $r): the ingress exposes actuator"
        Register-Failure $ExitCodes.Actuator
    } elseif ($r.Status -eq 0) {
        Add-Result 15 "$u not reachable" 'FAIL' "$(Get-StatusText $r): host unreachable, cannot judge"
        Register-Failure $ExitCodes.Actuator
    } else {
        Add-Result 15 "$u not reachable" 'PASS' (Get-StatusText $r)
    }
}

# ---- 16: unauthenticated API is 401 -----------------------------------------------------------------
$r = Invoke-SmokeRequest $urls.stations $null
if ($r.Status -eq 401) { Add-Result 16 'GET /api/stations without a token' 'PASS' 'HTTP 401' }
else { Add-Result 16 'GET /api/stations without a token' 'FAIL' "$(Get-StatusText $r), expected 401"; Register-Failure $ExitCodes.Unauthorized }

# ---- 17: station handshake needs Basic auth ---------------------------------------------------------
foreach ($case in @(@('without Authorization', $null), @('with a wrong secret', $wrongBasic))) {
    $status = 0
    $detail = ''
    try { $status = Get-HandshakeStatus $urls.ocppStation $case[1] } catch { $detail = Hide-Secret $_.Exception.Message $allSecrets }
    if ($status -eq 401) { Add-Result 17 "WebSocket $($case[0])" 'PASS' 'handshake HTTP 401' }
    else {
        $what = if ($status -eq 101) { 'handshake ACCEPTED' } elseif ($status -eq 0) { "no HTTP status $detail" } else { "handshake HTTP $status" }
        Add-Result 17 "WebSocket $($case[0])" 'FAIL' "$what, expected 401"
        Register-Failure $ExitCodes.WebSocketAuth
    }
}

# ---- 18: the dashboard files are served without a token -----------------------------------------------
$dashboardChecks = @(
    @('GET /', $urls.root, $true),
    @('GET /index.html', $urls.index, $false),
    @('GET /app.js', $urls.appJs, $false),
    @('GET /style.css', $urls.styleCss, $false)
)
foreach ($c in $dashboardChecks) {
    $r = Invoke-SmokeRequest $c[1] $null
    if ($r.Status -ne 200) {
        Add-Result 18 "$($c[0]) without a token" 'FAIL' "$(Get-StatusText $r), expected 200"
        Register-Failure $ExitCodes.Dashboard
    } elseif ($c[2] -and -not (Test-DashboardBody $r.Body)) {
        Add-Result 18 "$($c[0]) without a token" 'FAIL' 'HTTP 200 but the body has no <title>ChargeFlow</title>'
        Register-Failure $ExitCodes.Dashboard
    } else {
        Add-Result 18 "$($c[0]) without a token" 'PASS' 'HTTP 200'
    }
}

# ---- 19: the demo token is read-only (only with -DemoToken) -------------------------------------------
if ($demoBearer) {
    $r = Invoke-SmokeRequest $urls.stations $demoBearer
    if ($r.Status -eq 200) { Add-Result 19 'GET /api/stations with the demo token' 'PASS' 'HTTP 200' }
    else { Add-Result 19 'GET /api/stations with the demo token' 'FAIL' "$(Get-StatusText $r), expected 200"; Register-Failure $ExitCodes.DemoToken }

    # 401, not 403: session-service does not know the demo token at all, so it is unauthenticated there
    # (api-dashboard would answer 403 for a known read-only role). The endpoint takes no body: were the
    # token wrongly accepted, this PUT would rotate the -StationId secret, so check 11 later in this run
    # fails too (the exit code stays 19, the first failure) and a new secret must be issued (runbook step 8).
    $r = Invoke-SmokeRequest $urls.adminCredential $demoBearer 'PUT'
    if ($r.Status -eq 401) { Add-Result 19 'PUT /admin/stations/<id>/credential with the demo token' 'PASS' 'HTTP 401' }
    else { Add-Result 19 'PUT /admin/stations/<id>/credential with the demo token' 'FAIL' "$(Get-StatusText $r), expected 401"; Register-Failure $ExitCodes.DemoToken }
} else {
    Add-Result 19 'demo token checks' 'SKIP' 'no -DemoToken / CHARGEFLOW_DEMO_TOKEN'
}

# ---- 10: baseline -----------------------------------------------------------------------------------
$apiBefore = $null
$ocpiBefore = $null
$r = Invoke-SmokeRequest $urls.cdrs $bearer
$total = if ($r.Status -eq 200) { Get-JsonCount $r.Body 'totalItems' } else { $null }
if ($null -ne $total) {
    $apiBefore = $total
    Add-Result 10 'baseline /api/cdrs' 'PASS' "totalItems $apiBefore for $StationId"
} else {
    Add-Result 10 'baseline /api/cdrs' 'FAIL' "$(Get-StatusText $r), expected 200 with a JSON totalItems"
    Register-Failure $ExitCodes.Baseline
}
if ($ocpiAuth) {
    $r = Invoke-SmokeRequest $urls.ocpiCdrs $ocpiAuth
    $statusCode = $null
    if ($r.Status -eq 200) { $statusCode = Get-JsonProperty (ConvertFrom-JsonOrNull $r.Body) 'status_code' }
    $total = Get-HeaderValue $r.Headers 'X-Total-Count'
    if ($r.Status -eq 200 -and $statusCode -eq 1000 -and $total -match '^\d+$') {
        $ocpiBefore = [long]$total
        Add-Result 10 'baseline OCPI cdrs' 'PASS' "X-Total-Count $ocpiBefore"
    } else {
        Add-Result 10 'baseline OCPI cdrs' 'FAIL' "$(Get-StatusText $r), status_code $statusCode, X-Total-Count '$total'"
        Register-Failure $ExitCodes.Baseline
    }
} else {
    Add-Result 10 'baseline OCPI cdrs' 'SKIP' 'no -OcpiToken / CHARGEFLOW_OCPI_TOKEN'
}

# ---- 11: one k6 station session ---------------------------------------------------------------------
$smokeStart = [DateTimeOffset]::UtcNow
$k6Ok = $false
if ($null -ne $apiBefore) {
    Write-Host "==> k6 ${K6Image}: one session of $StationId over $($urls.ocppBase) (about 30 s)"
    $k6Exit = -1
    $env:STATION_PASSWORD = $stationSecretPlain
    $prev = $ErrorActionPreference
    try {
        # docker writes progress to stderr; that must not become a terminating error.
        $ErrorActionPreference = 'Continue'
        & docker @k6Args 2>&1 | ForEach-Object { Write-Host (Hide-Secret ([string]$_) $allSecrets) }
        $k6Exit = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $prev
        Remove-Item Env:STATION_PASSWORD -ErrorAction SilentlyContinue
        & docker rm -f $k6Name 2>&1 | Out-Null
    }
    if ($k6Exit -eq 0) { $k6Ok = $true; Add-Result 11 'k6 station session' 'PASS' 'k6 exit 0 (one session, all checks passed)' }
    else { Add-Result 11 'k6 station session' 'FAIL' "k6 exit $k6Exit (99 = a threshold: checks or p95 RTT > $RttP95Ms ms)"; Register-Failure $ExitCodes.K6 }
} else {
    Add-Result 11 'k6 station session' 'SKIP' 'baseline failed'
}

# ---- 12: the CDR arrives ----------------------------------------------------------------------------
$sessionId = $null
if ($k6Ok) {
    $deadline = (Get-Date).AddSeconds($TimeoutSeconds)
    $apiAfter = $apiBefore
    $page = $null
    $readPage = {
        $resp = Invoke-SmokeRequest $urls.cdrs $bearer
        if ($resp.Status -eq 200) {
            $json = ConvertFrom-JsonOrNull $resp.Body
            $n = Get-JsonCount $resp.Body 'totalItems'
            if ($null -ne $n) { $script:page = $json; $script:apiAfter = $n }
        }
    }
    do {
        Start-Sleep -Seconds 3
        & $readPage
    } while ($apiAfter -le $apiBefore -and (Get-Date) -lt $deadline)
    # One more read after a short pause: a second CDR (should never happen) would show up here.
    Start-Sleep -Seconds 3
    & $readPage
    $firstItem = @(Get-JsonProperty $page 'items') | Select-Object -First 1
    $sessionId = [string](Get-JsonProperty $firstItem 'sessionId')
    if ((Test-RoseByOne $apiBefore $apiAfter) -and $sessionId) {
        Add-Result 12 '/api/cdrs rose by one' 'PASS' "totalItems $apiBefore -> $apiAfter, session $sessionId"
    } else {
        $sessionId = $null
        Add-Result 12 '/api/cdrs rose by one' 'FAIL' "totalItems $apiBefore -> $apiAfter after $TimeoutSeconds s (or no readable JSON page)"
        Register-Failure $ExitCodes.ApiCdrCount
    }

    # ---- 13: OCPI sees it too -----------------------------------------------------------------------
    $label13 = if ($SimulatorRunning) { 'OCPI X-Total-Count rose by at least one' } else { 'OCPI X-Total-Count rose by one' }
    if ($ocpiAuth -and $null -ne $ocpiBefore) {
        $r = Invoke-SmokeRequest $urls.ocpiCdrs $ocpiAuth
        $total = Get-HeaderValue $r.Headers 'X-Total-Count'
        $roseOk = $false
        if ($r.Status -eq 200) {
            $roseOk = if ($SimulatorRunning) { Test-RoseAtLeastOne $ocpiBefore $total } else { Test-RoseByOne $ocpiBefore $total }
        }
        if ($r.Status -eq 200 -and $roseOk) {
            Add-Result 13 $label13 'PASS' ("$ocpiBefore -> $total" + $(if ($SimulatorRunning) { ' (simulator running: other CDRs may be included)' } else { '' }))
        } else {
            Add-Result 13 $label13 'FAIL' "$(Get-StatusText $r), $ocpiBefore -> '$total' (does $StationId have a row in ocpi.station_location?)"
            Register-Failure $ExitCodes.OcpiCdrCount
        }
    } else {
        Add-Result 13 $label13 'SKIP' 'no OCPI token or baseline'
    }

    # ---- 14: no anomaly -----------------------------------------------------------------------------
    if ($sessionId) {
        Start-Sleep -Seconds $AnomalyGraceSeconds
        $anomalyUrl = New-HttpsUrl $HostName '/api/anomalies' ([ordered]@{ from = (Format-UtcIso $smokeStart.AddSeconds(-60)); size = 100 })
        $r = Invoke-SmokeRequest $anomalyUrl $bearer
        $json = if ($r.Status -eq 200) { ConvertFrom-JsonOrNull $r.Body } else { $null }
        # An empty list is the normal case, so test for the property, not for a non-empty value.
        $hasItems = $json -is [System.Management.Automation.PSCustomObject] -and $null -ne $json.PSObject.Properties['items']
        if ($hasItems) {
            $hits = @(@(Get-JsonProperty $json 'items') | Where-Object { [string](Get-JsonProperty $_ 'sessionId') -eq $sessionId })
            if ($hits.Count -eq 0) { Add-Result 14 'no anomaly for the smoke session' 'PASS' "none for $sessionId" }
            else {
                Add-Result 14 'no anomaly for the smoke session' 'FAIL' ("finding(s): " + (($hits | ForEach-Object { "$(Get-JsonProperty $_ 'rule')/$(Get-JsonProperty $_ 'severity')" }) -join ', '))
                Register-Failure $ExitCodes.Anomaly
            }
        } else {
            Add-Result 14 'no anomaly for the smoke session' 'FAIL' "$(Get-StatusText $r), expected 200 with a JSON items list"
            Register-Failure $ExitCodes.Anomaly
        }
    } else {
        Add-Result 14 'no anomaly for the smoke session' 'SKIP' 'no smoke session id'
    }
} else {
    foreach ($c in 12, 13, 14) { Add-Result $c 'CDR, OCPI and anomaly checks' 'SKIP' 'no k6 session' }
}

Write-Host ''
$results | Format-Table -AutoSize | Out-String | Write-Host
if ($null -eq $firstFailure) {
    Write-Host 'PASS: ChargeFlow Azure smoke' -ForegroundColor Green
    exit $ExitCodes.Pass
}
Write-Host "FAIL: ChargeFlow Azure smoke (exit $firstFailure)" -ForegroundColor Red
exit $firstFailure
