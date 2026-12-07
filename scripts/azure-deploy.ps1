#Requires -Version 7.4

<#
.SYNOPSIS
    Guided deploy and teardown of the ChargeFlow Azure stack: docs/azure.md as a script, one phase per switch.

.DESCRIPTION
    Automates everything in the runbook except the typing of three tokens into hidden prompts. Run from any
    directory with pwsh 7.4+, az, terraform, gh and kubectl installed, after `az login`.

      -Phase Init        write scripts/azure-deploy.local.json (git-ignored, no secrets): subscription and tenant
                         the wrapper may deploy to, the state storage account from azure-bootstrap.ps1, and a
                         SEPARATE kubeconfig path (never ~/.kube/config)
      -Phase Foundation  terraform init/plan/apply of deploy/terraform, the four GitHub variables, AKS credentials.
                         The AKS API server is limited to this machine's public IPv4 (/32, looked up at
                         api.ipify.org) unless terraform.tfvars sets aks_authorized_ip_ranges itself;
                         -ApiServerIp gives the ranges instead, -AllowAnyApiServerIp leaves it open
      -Phase Secrets     the four operator-made Key Vault secrets: three hidden token prompts (stored as SHA-256 hex)
                         and simulator-seed (generated in memory, sent by REST); names already present are skipped
                         unless -RotateSecrets
      -Phase Addons      checks the NginxIngressController, then init/plan/apply of deploy/terraform/addons with
                         acme_server=production; the ACME email comes from TF_VAR_acme_email (or a prompt)
      -Phase Images      re-runs the latest "Images and cluster" workflow on main and waits (skipped when ACR already
                         holds images, unless -Force)
      -Phase Wait        waits for all deployments and the Certificate chargeflow-tls
      -Phase Info        prints the host, the dashboard URL and the next commands
      -Phase All         Foundation, Secrets, Addons, Images, Wait, Info
      -Destroy           addons destroy, foundation destroy (watching AKS for the platform rolling-upgrade hang),
                         then deletes the four GitHub variables and reports what remains

    Every phase inspects reality first, so after a failure the same command continues where it stopped. Each apply
    shows the plan counts and asks you to type a word; destroy asks for the resource group name. -Yes skips those
    questions. A different active Azure subscription than the config's is always a hard stop.

    Secrets: tokens, their hashes and the seed exist only in this process's memory. They are never on a command
    line (except the hash of a token in `az keyvault secret set --value`, as in the runbook, which is not reversible),
    in a file, in an environment variable of a child process, or printed; -DryRun masks them. No SecureString is
    ever passed to a child pwsh.

    Tokens: at least 32 characters, no whitespace, and at least 12 different characters; let the password manager
    generate them (43+ characters of letters, digits, '-' and '_' as in docs/azure.md step 4). The tokens are
    hashed with plain SHA-256 and the services do not rate-limit attempts (ADR 0010), so their length and
    randomness are the protection.

    -DryRun prints every command with secrets masked and runs nothing (no login needed). -SelfTest unit-tests the
    pure helpers.

    Exit codes: 0 ok, 2 bad input or config, 3 self-test failed, 10 wrong subscription or not logged in, 11 tool
    missing, 12 not confirmed, 20 terraform or a command failed (run the same phase again), 21 secrets incomplete,
    22 ingress controller differs from what the addons root expects, 23 GitHub step failed, 24 CI run failed,
    25 wait timed out, 26 teardown incomplete.

.EXAMPLE
    pwsh scripts/azure-deploy.ps1 -Phase All -DryRun
.EXAMPLE
    pwsh scripts/azure-deploy.ps1 -Phase Init
    pwsh scripts/azure-deploy.ps1 -Phase All
.EXAMPLE
    pwsh scripts/azure-deploy.ps1 -Destroy
.EXAMPLE
    pwsh scripts/azure-deploy.ps1 -Phase Foundation -ApiServerIp 203.0.113.7,198.51.100.0/28
#>
[CmdletBinding()]
param(
    [ValidateSet('Init', 'Foundation', 'Secrets', 'Addons', 'Images', 'Wait', 'Info', 'All')]
    [string] $Phase = '',
    [switch] $Destroy,
    [switch] $Yes,
    [switch] $DryRun,
    [switch] $SelfTest,
    [switch] $RotateSecrets,
    [switch] $Force,
    [string] $ConfigPath = '',
    [ValidateRange(1, 240)]
    [int] $DestroyWatchMinutes = 15,
    [string[]] $ApiServerIp = @(),
    [switch] $AllowAnyApiServerIp
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

# terraform prints UTF-8 (box-drawing characters); without this the terminal shows them as mojibake.
try { [Console]::OutputEncoding = [Text.UTF8Encoding]::new($false); $OutputEncoding = [Console]::OutputEncoding } catch { }

$ExitCodes = [ordered]@{
    Ok              = 0
    Input           = 2
    SelfTest        = 3
    Subscription    = 10
    ToolMissing     = 11
    Declined        = 12
    Terraform       = 20
    Secrets         = 21
    IngressMismatch = 22
    GitHub          = 23
    CiFailed        = 24
    WaitTimeout     = 25
    Teardown        = 26
}

class DeployError : System.Exception {
    [int] $Code
    DeployError([string] $Message, [int] $Code) : base($Message) { $this.Code = $Code }
}

# ---- pure helpers (covered by -SelfTest) -----------------------------------------------------------

function Get-Sha256Hex([string] $Text) {
    $sha = [Security.Cryptography.SHA256]::Create()
    try { return (($sha.ComputeHash([Text.Encoding]::UTF8.GetBytes($Text)) | ForEach-Object { $_.ToString('x2') }) -join '') }
    finally { $sha.Dispose() }
}

# 48 random bytes, base64 (64 characters; session-service needs at least 32), as docs/azure.md step 4.
function New-SimulatorSeed {
    $bytes = [byte[]]::new(48)
    [Security.Cryptography.RandomNumberGenerator]::Fill($bytes)
    return [Convert]::ToBase64String($bytes)
}

# The three tokens come from a password manager. The services store them as unsalted SHA-256 and do not
# rate-limit attempts (ADR 0010), which is only sound for long random tokens, so: at least 32 characters, no
# whitespace, and at least 12 different characters (rejects 'aaaa...' and short repeated patterns). The runbook
# recommends 43+ base64url characters generated by the password manager.
$MinTokenLength = 32
$MinTokenDistinctChars = 12
function Test-TokenShape([string] $Token) {
    if ([string]::IsNullOrEmpty($Token) -or $Token -cnotmatch "^\S{$MinTokenLength,}$") { return $false }
    return [Collections.Generic.HashSet[char]]::new($Token.ToCharArray()).Count -ge $MinTokenDistinctChars
}

# ---- AKS API server ranges ---------------------------------------------------------------------------

# A public, unicast IPv4 address (no private, loopback, link-local, CGNAT, multicast or reserved range): what
# the AKS API server can usefully allow for the operator's machine.
function Test-PublicIPv4([string] $Ip) {
    $addr = $null
    if ([string]::IsNullOrWhiteSpace($Ip) -or -not [Net.IPAddress]::TryParse($Ip.Trim(), [ref] $addr)) { return $false }
    if ($addr.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork -or $addr.ToString() -ne $Ip.Trim()) { return $false }
    $b = $addr.GetAddressBytes()
    if ($b[0] -in 0, 10, 127 -or $b[0] -ge 224) { return $false }
    if ($b[0] -eq 100 -and $b[1] -ge 64 -and $b[1] -le 127) { return $false }   # CGNAT 100.64.0.0/10
    if ($b[0] -eq 169 -and $b[1] -eq 254) { return $false }
    if ($b[0] -eq 172 -and $b[1] -ge 16 -and $b[1] -le 31) { return $false }
    if ($b[0] -eq 192 -and $b[1] -eq 168) { return $false }
    return $true
}

# '203.0.113.7' -> '203.0.113.7/32'; '198.51.100.0/28' stays; anything else (IPv6, private, bad prefix) -> $null.
function ConvertTo-ApiServerRange([string] $Value) {
    if ($Value -cnotmatch '^\s*([0-9.]+)(?:/([0-9]{1,2}))?\s*$') { return $null }
    $ip = $Matches[1]; $prefix = if ($Matches[2]) { [int] $Matches[2] } else { 32 }
    if (-not (Test-PublicIPv4 $ip) -or $prefix -lt 8 -or $prefix -gt 32) { return $null }
    return "$ip/$prefix"
}

# HCL/JSON list for TF_VAR_aks_authorized_ip_ranges.
function Format-RangesTfVar([string[]] $Ranges) {
    return '[' + ((@($Ranges) | ForEach-Object { '"' + $_ + '"' }) -join ',') + ']'
}

# True when terraform.tfvars assigns the variable on an uncommented line: then the file decides, not the wrapper
# (terraform.tfvars also outranks TF_VAR_ environment variables).
function Test-TfvarsSetsApiServerRanges([string] $Text) {
    return [bool] ($Text -cmatch '(?m)^[ \t]*aks_authorized_ip_ranges[ \t]*=')
}

# The main vault's secret names, which the services' SecretProviderClass mounts: the first seven are written by
# Terraform (the five service roles' Postgres passwords, ADR 0021, then redis-key and kafka-jaas), the other four
# are operator-made. The administrator's db-password is not here: it is in the db-admin vault (ADR 0022).
function Get-KeyVaultSecretNames {
    return @('db-password-session', 'db-password-billing', 'db-password-ocpi', 'db-password-anomaly', 'db-password-dashboard',
        'redis-key', 'kafka-jaas', 'api-token-sha256', 'ocpi-token-sha256', 'demo-token-sha256', 'simulator-seed')
}

# The db-admin vault's secret names, all written by Terraform and read only by the db-roles Job (ADR 0022): the
# administrator's password and a copy of each service role's.
function Get-DbAdminKeyVaultSecretNames {
    return @('db-password', 'db-password-session', 'db-password-billing', 'db-password-ocpi', 'db-password-anomaly', 'db-password-dashboard')
}

function Hide-Secret([string] $Text, [string[]] $Secrets) {
    foreach ($secret in $Secrets) {
        if ([string]::IsNullOrEmpty($secret)) { continue }
        $b64 = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($secret))
        $Text = $Text.Replace($secret, '***').Replace($b64, '***')
    }
    return $Text
}

# One printable line for a command: secrets masked first, then arguments with spaces quoted.
function Format-Command([string] $Name, [string[]] $Arguments, [string[]] $Secrets) {
    $parts = foreach ($a in $Arguments) {
        $m = Hide-Secret $a $Secrets
        if ($m -match '[\s"]') { '"' + ($m -replace '"', '\"') + '"' } else { $m }
    }
    return (@($Name) + @($parts)) -join ' '
}

# The user's own ~/.kube/config must never be written (the first apply found it malformed).
function Test-KubeconfigPath([string] $Path) {
    if ([string]::IsNullOrWhiteSpace($Path)) { return $false }
    $full = [IO.Path]::GetFullPath($Path)
    $default = [IO.Path]::GetFullPath((Join-Path (Join-Path $HOME '.kube') 'config'))
    return -not [string]::Equals($full, $default, [StringComparison]::OrdinalIgnoreCase)
}

# Problems found in the local config object (empty = valid).
function Test-DeployConfig($Config) {
    $problems = [System.Collections.Generic.List[string]]::new()
    function Get-Prop($o, [string] $n) { $p = $o.PSObject.Properties[$n]; if ($p) { [string] $p.Value } else { '' } }
    if ((Get-Prop $Config 'subscriptionId') -cnotmatch '^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$') { $problems.Add('subscriptionId must be a GUID') }
    if ((Get-Prop $Config 'tenantId') -cnotmatch '^[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$') { $problems.Add('tenantId must be a GUID') }
    if ((Get-Prop $Config 'storageAccount') -cnotmatch '^[a-z0-9]{3,24}$') { $problems.Add('storageAccount must be the 3-24 character state storage account name from azure-bootstrap.ps1') }
    if (-not (Test-KubeconfigPath (Get-Prop $Config 'kubeconfig'))) { $problems.Add('kubeconfig must be a path other than ~/.kube/config') }
    $repo = Get-Prop $Config 'githubRepo'
    if ($repo -and $repo -cnotmatch '^[\w.-]+/[\w.-]+$') { $problems.Add('githubRepo must look like owner/repo') }
    return , $problems.ToArray()
}

function Test-SubscriptionMatch([string] $Actual, [string] $Expected) {
    return (-not [string]::IsNullOrWhiteSpace($Expected)) -and [string]::Equals($Actual, $Expected, [StringComparison]::OrdinalIgnoreCase)
}

# Counts from `terraform plan -no-color` output, or $null when the output is not recognisable.
function Get-PlanCounts([string] $PlanText) {
    $m = [regex]::Match($PlanText, 'Plan: (?:(\d+) to import, )?(\d+) to add, (\d+) to change, (\d+) to destroy')
    if ($m.Success) {
        $imports = if ($m.Groups[1].Success) { [int] $m.Groups[1].Value } else { 0 }
        return @{ Import = $imports; Add = [int] $m.Groups[2].Value; Change = [int] $m.Groups[3].Value; Destroy = [int] $m.Groups[4].Value }
    }
    if ($PlanText -match 'No changes\.') { return @{ Import = 0; Add = 0; Change = 0; Destroy = 0 } }
    return $null
}

# The foundation apply sometimes needs a re-run while role assignments propagate (docs/azure.md, step 2).
function Test-RbacWaitFailure([string] $Text) {
    return $Text -match '(Forbidden|StatusCode=403|LinkedAuthorizationFailed|Caller is not authorized|AuthorizationFailed)'
}

function Get-ConfirmationOk([string] $Typed, [string] $Expected) {
    return (-not [string]::IsNullOrEmpty($Expected)) -and ($Typed.Trim() -ceq $Expected)
}

# What to do about a waiting AKS delete (docs/azure.md, Teardown 2): Failed means the platform rolling
# upgrade blocked it; a delete that runs far past a normal one (6 minutes measured) is the same hang.
function Resolve-DestroyAction([string] $State, [double] $Minutes, [int] $LimitMinutes) {
    if ([string]::IsNullOrWhiteSpace($State) -or $State -eq 'NotFound') { return 'Done' }
    if ($State -eq 'Failed') { return 'CancelUpgradeAndDelete' }
    if ($State -eq 'Deleting' -and $Minutes -ge $LimitMinutes) { return 'CancelUpgrade' }
    return 'Wait'
}

# `kubectl get deployments -o json`: at least one, and every one has all its replicas ready.
function Test-DeploymentsReady([string] $Json) {
    $items = @((ConvertFrom-Json $Json).items)
    if ($items.Count -eq 0) { return $false }
    foreach ($d in $items) {
        $ready = $d.status.PSObject.Properties['readyReplicas']
        if (-not $ready -or [int] $ready.Value -lt [int] $d.spec.replicas) { return $false }
    }
    return $true
}


function Invoke-SelfTest {
    function Assert([string] $Name, [bool] $Condition) {
        $script:selfTestCount++
        if ($Condition) { Write-Host "ok    $Name" }
        else { Write-Host "FAIL  $Name" -ForegroundColor Red; $script:selfTestFailures++ }
    }
    $script:selfTestCount = 0
    $script:selfTestFailures = 0

    Assert 'sha256 of abc' ((Get-Sha256Hex 'abc') -ceq 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad')
    Assert 'sha256 of empty' ((Get-Sha256Hex '') -ceq 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855')
    $seed = New-SimulatorSeed
    Assert 'seed is 48 random bytes in base64' (([Convert]::FromBase64String($seed)).Length -eq 48)
    Assert 'two seeds differ' ($seed -cne (New-SimulatorSeed))

    Assert 'token shape accepts 43 base64url chars' (Test-TokenShape 'q3J-9xZ_bT7mWc2LkP0vYh8RsNd4FgUe6Ai1Ho5Bj_E')
    Assert 'token shape accepts a 32-char token with symbols' (Test-TokenShape 'aB3!x#Yz9$kLm2@Pq7%rS5^tU8&vW1*Z')
    Assert 'token shape rejects a 31-char token' (-not (Test-TokenShape 'aB3!x#Yz9$kLm2@Pq7%rS5^tU8&vW1*'))
    Assert 'token shape rejects a 20-char token' (-not (Test-TokenShape 'abcdefghij0123456789'))
    Assert 'token shape rejects a long repeated pattern' ((-not (Test-TokenShape ('a' * 40))) -and (-not (Test-TokenShape ('abc123' * 8))))
    Assert 'token shape counts distinct characters case-sensitively' (Test-TokenShape ('abcdefABCDEF' * 3))
    Assert 'token shape rejects short' (-not (Test-TokenShape 'short'))
    Assert 'token shape rejects whitespace' ((-not (Test-TokenShape ('a' * 40 + ' b'))) -and (-not (Test-TokenShape ("a`tb" + 'c' * 30))))
    Assert 'token shape rejects empty and null' ((-not (Test-TokenShape '')) -and (-not (Test-TokenShape $null)))

    Assert 'public ipv4 accepted' ((Test-PublicIPv4 '203.0.113.7') -and (Test-PublicIPv4 '8.8.8.8'))
    Assert 'private, loopback, CGNAT, link-local ipv4 refused' (-not ((Test-PublicIPv4 '10.1.2.3') -or (Test-PublicIPv4 '172.16.0.1') -or (Test-PublicIPv4 '192.168.1.1') -or (Test-PublicIPv4 '127.0.0.1') -or (Test-PublicIPv4 '100.64.0.1') -or (Test-PublicIPv4 '169.254.1.1')))
    Assert 'ipv6, multicast, garbage and padded forms refused' (-not ((Test-PublicIPv4 '2001:db8::1') -or (Test-PublicIPv4 '224.0.0.1') -or (Test-PublicIPv4 'nope') -or (Test-PublicIPv4 '') -or (Test-PublicIPv4 '8.8.8')))
    Assert 'range: bare ip becomes /32' ((ConvertTo-ApiServerRange '203.0.113.7') -ceq '203.0.113.7/32')
    Assert 'range: cidr kept' ((ConvertTo-ApiServerRange ' 198.51.100.0/28 ') -ceq '198.51.100.0/28')
    Assert 'range: private, too wide, ipv6 and garbage refused' (($null -eq (ConvertTo-ApiServerRange '10.0.0.0/8')) -and ($null -eq (ConvertTo-ApiServerRange '8.0.0.0/4')) -and ($null -eq (ConvertTo-ApiServerRange '2001:db8::/64')) -and ($null -eq (ConvertTo-ApiServerRange '1.2.3.4/33')) -and ($null -eq (ConvertTo-ApiServerRange 'x')))
    Assert 'ranges tf var' ((Format-RangesTfVar @('203.0.113.7/32', '198.51.100.0/28')) -ceq '["203.0.113.7/32","198.51.100.0/28"]')
    Assert 'tfvars: assignment detected' (Test-TfvarsSetsApiServerRanges "location = ""x""`naks_authorized_ip_ranges = [""203.0.113.7/32""]`n")
    Assert 'tfvars: commented line ignored' (-not (Test-TfvarsSetsApiServerRanges "# aks_authorized_ip_ranges = [""<your public IP>/32""]`n"))
    Assert 'tfvars: empty file' (-not (Test-TfvarsSetsApiServerRanges ''))

    Assert 'Hide-Secret removes the secret and its base64' ((Hide-Secret 'a=s3cr3t b=czNjcjN0 c=x' @('s3cr3t', '', $null)) -ceq 'a=*** b=*** c=x')
    Assert 'Format-Command quotes and masks' ((Format-Command 'az' @('keyvault', 'secret', 'set', '--value', 'abc def') @('abc def')) -ceq 'az keyvault secret set --value ***')
    Assert 'Format-Command quotes spaces' ((Format-Command 'gh' @('variable', 'set', 'X', '--body', 'a b') @()) -ceq 'gh variable set X --body "a b"')

    $good = [pscustomobject]@{
        subscriptionId = '11111111-2222-3333-4444-555555555555'; tenantId = 'cf59e93f-3794-4cc0-ae0f-1d6675ebe042'
        storageAccount = 'chargeflowtfabc123'; kubeconfig = (Join-Path (Join-Path $HOME '.kube') 'chargeflow-azure.config')
    }
    Assert 'config: good one has no problems' ((Test-DeployConfig $good).Count -eq 0)
    $bad = $good.PSObject.Copy(); $bad.storageAccount = '<account>'
    Assert 'config: placeholder storage account is a problem' ((Test-DeployConfig $bad).Count -eq 1)
    $bad = $good.PSObject.Copy(); $bad.tenantId = 'nope'
    Assert 'config: bad tenant id is a problem' ((Test-DeployConfig $bad).Count -eq 1)
    $bad = $good.PSObject.Copy(); $bad.kubeconfig = (Join-Path (Join-Path $HOME '.kube') 'config')
    Assert 'config: the default kubeconfig is refused' ((Test-DeployConfig $bad).Count -eq 1)
    Assert 'config: missing property is a problem' ((Test-DeployConfig ([pscustomobject]@{ tenantId = $good.tenantId })).Count -ge 3)
    Assert 'kubeconfig guard: relative path to ~/.kube/config refused' (-not (Test-KubeconfigPath (Join-Path $HOME '.kube/../.kube/config')))
    Assert 'kubeconfig guard: separate file accepted' (Test-KubeconfigPath (Join-Path (Join-Path $HOME '.kube') 'cf.config'))

    Assert 'subscription match, case-insensitive' (Test-SubscriptionMatch 'ABC' 'abc')
    Assert 'subscription mismatch' (-not (Test-SubscriptionMatch 'abc' 'abd'))
    Assert 'subscription match needs a value' (-not (Test-SubscriptionMatch '' ''))

    $c = Get-PlanCounts "Plan: 3 to add, 1 to change, 0 to destroy.`n"
    Assert 'plan counts' (($c.Add -eq 3) -and ($c.Change -eq 1) -and ($c.Destroy -eq 0))
    $c = Get-PlanCounts "No changes. Your infrastructure matches the configuration."
    Assert 'plan counts: no changes' (($c.Add -eq 0) -and ($c.Change -eq 0) -and ($c.Destroy -eq 0))
    $c = Get-PlanCounts "Plan: 1 to import, 2 to add, 1 to change, 0 to destroy.`n"
    Assert 'plan counts: imports are counted (the addons root imports the ingress controller)' (($c.Import -eq 1) -and ($c.Add -eq 2) -and ($c.Change -eq 1) -and ($c.Destroy -eq 0))
    Assert 'plan counts: import-only plan is not empty' ((Get-PlanCounts 'Plan: 1 to import, 0 to add, 0 to change, 0 to destroy.').Import -eq 1)
    Assert 'plan counts: unparsable is null' ($null -eq (Get-PlanCounts 'garbage'))

    Assert 'rbac wait: 403 recognised' (Test-RbacWaitFailure 'Error: ... StatusCode=403 Code="Forbidden" ...')
    Assert 'rbac wait: LinkedAuthorizationFailed recognised' (Test-RbacWaitFailure 'LinkedAuthorizationFailed')
    Assert 'rbac wait: quota error is not an rbac wait' (-not (Test-RbacWaitFailure 'QuotaExceeded: cores'))

    Assert 'confirmation is exact and case-sensitive' ((Get-ConfirmationOk 'chargeflow-rg' 'chargeflow-rg') -and -not (Get-ConfirmationOk 'Chargeflow-rg' 'chargeflow-rg') -and -not (Get-ConfirmationOk '' 'x'))

    Assert 'destroy: Deleting for 5 min waits' ((Resolve-DestroyAction 'Deleting' 5 15) -eq 'Wait')
    Assert 'destroy: Deleting past the limit cancels the upgrade' ((Resolve-DestroyAction 'Deleting' 16 15) -eq 'CancelUpgrade')
    Assert 'destroy: Failed cancels and deletes again' ((Resolve-DestroyAction 'Failed' 2 15) -eq 'CancelUpgradeAndDelete')
    Assert 'destroy: gone is done' (((Resolve-DestroyAction '' 0 15) -eq 'Done') -and ((Resolve-DestroyAction 'NotFound' 0 15) -eq 'Done'))

    $ready = '{"items":[{"spec":{"replicas":1},"status":{"readyReplicas":1}},{"spec":{"replicas":2},"status":{"readyReplicas":2}}]}'
    $notReady = '{"items":[{"spec":{"replicas":1},"status":{"readyReplicas":1}},{"spec":{"replicas":2},"status":{}}]}'
    Assert 'deployments ready: all replicas ready' (Test-DeploymentsReady $ready)
    Assert 'deployments ready: one missing readyReplicas' (-not (Test-DeploymentsReady $notReady))
    Assert 'deployments ready: none yet is not ready' (-not (Test-DeploymentsReady '{"items":[]}'))
    Assert 'main vault: eleven secret names, seven written by terraform' (((Get-KeyVaultSecretNames).Count -eq 11) -and ((Get-KeyVaultSecretNames).Contains('simulator-seed')) -and ((Get-KeyVaultSecretNames).Contains('db-password-dashboard')))
    Assert 'main vault: no administrator password (ADR 0022)' (-not ((Get-KeyVaultSecretNames).Contains('db-password')))
    Assert 'db-admin vault: db-password and the five role copies' (((Get-DbAdminKeyVaultSecretNames).Count -eq 6) -and ((Get-DbAdminKeyVaultSecretNames).Contains('db-password')) -and
        (@(Get-KeyVaultSecretNames | Where-Object { $_ -like 'db-password-*' } | Where-Object { (Get-DbAdminKeyVaultSecretNames) -notcontains $_ }).Count -eq 0))
    Assert 'db-admin vault: no operator-made secret' (@(Get-DbAdminKeyVaultSecretNames | Where-Object { $_ -notlike 'db-password*' }).Count -eq 0)

    # the runner, against a harmless child process
    $r = Invoke-Native -Name pwsh -Arguments @('-NoProfile', '-Command', 'Write-Output ok; [Console]::Error.WriteLine(''bad''); exit 3') -AllowFailure
    Assert 'runner: exit code, stdout and stderr are separated' (($r.ExitCode -eq 3) -and ($r.Output -ceq 'ok') -and ($r.ErrorText -ceq 'bad'))
    $threw = $null; try { Invoke-Native -Name pwsh -Arguments @('-NoProfile', '-Command', 'exit 1') | Out-Null } catch { $threw = $_.Exception }
    Assert 'runner: a failure throws a DeployError with the terraform exit code' (($threw -is [DeployError]) -and ($threw.Code -eq $ExitCodes.Terraform))
    $envName = 'CF_DEPLOY_SELFTEST_' + [Guid]::NewGuid().ToString('N')
    $r = Invoke-Native -Name pwsh -Arguments @('-NoProfile', '-Command', ('Write-Output $env:' + $envName)) -Env @{ $envName = 'child-only' }
    Assert 'runner: Env reaches the child and is restored afterwards' (($r.Output -ceq 'child-only') -and ($null -eq [Environment]::GetEnvironmentVariable($envName)))
    Register-Secret 'sup3r-s3cret'
    $threw = $null; try { Invoke-Native -Name pwsh -Arguments @('-NoProfile', '-Command', 'Write-Output sup3r-s3cret; exit 1', 'sup3r-s3cret') | Out-Null } catch { $threw = $_.Exception.Message }
    Assert 'runner: a secret is masked in the failure message' (($threw -cnotmatch 'sup3r-s3cret') -and ($threw -cmatch '\*\*\*'))
    $script:Secrets.Clear()

    Assert 'exit codes are distinct' ((@($ExitCodes.Values | Select-Object -Unique)).Count -eq $ExitCodes.Count)

    if ($script:selfTestFailures -gt 0) {
        Write-Host "SELF-TEST FAILED: $($script:selfTestFailures) of $($script:selfTestCount) checks" -ForegroundColor Red
        return $false
    }
    Write-Host "SELF-TEST PASSED: $($script:selfTestCount) checks" -ForegroundColor Green
    return $true
}


# ---- command runner ---------------------------------------------------------------------------------
# Every external call goes through Invoke-Native: it prints the command with secrets masked, runs nothing
# under -DryRun, and returns ExitCode / Output (stdout) / ErrorText (stderr).

$RepoRoot = Split-Path -Parent $PSScriptRoot
$FoundationDir = Join-Path $RepoRoot 'deploy/terraform'
$AddonsDir = Join-Path $FoundationDir 'addons'
$GitHubVariables = @('AZURE_CLIENT_ID', 'AZURE_TENANT_ID', 'AZURE_SUBSCRIPTION_ID', 'ACR_LOGIN_SERVER')
$script:Secrets = [System.Collections.Generic.List[string]]::new()
$script:Config = $null
$script:KubeEnv = @{}

function Register-Secret([string] $Value) { if ($Value) { $script:Secrets.Add($Value) } }
function Write-Step([string] $Text) { Write-Host ''; Write-Host "== $Text" -ForegroundColor Cyan }
function Write-Note([string] $Text) { Write-Host $Text }

function Invoke-Native {
    param(
        [Parameter(Mandatory)] [string] $Name,
        [string[]] $Arguments = @(),
        [switch] $Stream,
        [switch] $AllowFailure,
        [string] $DryRunResult = '',
        [hashtable] $Env = @{}
    )
    Write-Host ('> ' + (Format-Command $Name $Arguments $script:Secrets.ToArray())) -ForegroundColor DarkGray
    if ($DryRun) {
        return [pscustomobject]@{ ExitCode = 0; Output = $DryRunResult; ErrorText = '' }
    }
    $saved = @{}
    foreach ($k in $Env.Keys) { $saved[$k] = [Environment]::GetEnvironmentVariable($k); [Environment]::SetEnvironmentVariable($k, [string] $Env[$k]) }
    $out = [System.Collections.Generic.List[string]]::new()
    $err = [System.Collections.Generic.List[string]]::new()
    try {
        & $Name @Arguments 2>&1 | ForEach-Object {
            if ($_ -is [System.Management.Automation.ErrorRecord]) { $line = $_.ToString(); $err.Add($line) } else { $line = [string] $_; $out.Add($line) }
            if ($Stream) { Write-Host (Hide-Secret $line $script:Secrets.ToArray()) }
        }
        $code = $LASTEXITCODE
    } finally {
        foreach ($k in $saved.Keys) { $old = if ($null -eq $saved[$k]) { [NullString]::Value } else { $saved[$k] }; [Environment]::SetEnvironmentVariable($k, $old) }
    }
    $result = [pscustomobject]@{ ExitCode = $code; Output = ($out -join "`n").Trim(); ErrorText = ($err -join "`n").Trim() }
    if ($code -ne 0 -and -not $AllowFailure) {
        $detail = Hide-Secret ($result.ErrorText + "`n" + $result.Output) $script:Secrets.ToArray()
        throw [DeployError]::new("$Name failed (exit $code): $(Format-Command $Name $Arguments $script:Secrets.ToArray())`n$detail", $ExitCodes.Terraform)
    }
    return $result
}

# Typed confirmation; -Yes skips it; -DryRun only says that it would ask.
function Confirm-Action([string] $Prompt, [string] $Expected) {
    if ($DryRun) { Write-Host "[dry-run] would ask: $Prompt (type '$Expected')" -ForegroundColor Yellow; return }
    if ($Yes) { Write-Host "-Yes given: not asking '$Prompt'" -ForegroundColor Yellow; return }
    $typed = Read-Host "$Prompt Type '$Expected' to continue"
    if (-not (Get-ConfirmationOk $typed $Expected)) { throw [DeployError]::new('Not confirmed; nothing was changed by this step.', $ExitCodes.Declined) }
}

function Get-TfOutput([string] $Dir, [string] $Name, [switch] $Optional) {
    $r = Invoke-Native -Name terraform -Arguments @("-chdir=$Dir", 'output', '-raw', $Name) -AllowFailure -DryRunResult "<$Name>"
    if ($r.ExitCode -ne 0 -or -not $r.Output) {
        if ($Optional) { return '' }
        throw [DeployError]::new("Terraform output '$Name' of $Dir is not available. Has that root been applied and initialised?", $ExitCodes.Terraform)
    }
    return $r.Output
}

# ---- config and preflight ----------------------------------------------------------------------------

function Get-ConfigPath { if ($ConfigPath) { $ConfigPath } else { Join-Path $PSScriptRoot 'azure-deploy.local.json' } }

function Read-DeployConfig {
    $path = Get-ConfigPath
    if (-not (Test-Path -LiteralPath $path)) {
        if ($DryRun) {
            Write-Host "[dry-run] $path does not exist; using placeholder values (run -Phase Init to create it)." -ForegroundColor Yellow
            return [pscustomobject]@{ subscriptionId = '00000000-0000-0000-0000-000000000000'; tenantId = '00000000-0000-0000-0000-000000000000'
                storageAccount = 'chargeflowtfexample'; kubeconfig = (Join-Path (Join-Path $HOME '.kube') 'chargeflow-azure.config') }
        }
        throw [DeployError]::new("No local config at $path. Run: pwsh scripts/azure-deploy.ps1 -Phase Init", $ExitCodes.Input)
    }
    try { $cfg = Get-Content -LiteralPath $path -Raw | ConvertFrom-Json } catch { throw [DeployError]::new("$path is not valid JSON: $($_.Exception.Message)", $ExitCodes.Input) }
    $problems = Test-DeployConfig $cfg
    if ($problems.Count -gt 0) { throw [DeployError]::new("$path is not usable:`n  - " + ($problems -join "`n  - "), $ExitCodes.Input) }
    return $cfg
}

function Get-RepoArgs { $r = $script:Config.PSObject.Properties['githubRepo']; if ($r -and $r.Value) { return @('--repo', [string] $r.Value) } else { return @() } }

function Assert-Preflight([switch] $NeedGitHub) {
    if ($DryRun) { Write-Host '[dry-run] skipping tool and login checks' -ForegroundColor Yellow; return }
    $tools = @('az', 'terraform', 'kubectl')
    if ($NeedGitHub) { $tools += 'gh' }
    foreach ($tool in $tools) {
        if (-not (Get-Command $tool -ErrorAction SilentlyContinue)) { throw [DeployError]::new("'$tool' is not on PATH.", $ExitCodes.ToolMissing) }
    }
    $json = (Invoke-Native -Name az -Arguments @('account', 'show', '--query', '{id:id, tenantId:tenantId}', '-o', 'json') -AllowFailure).Output
    if (-not $json) { throw [DeployError]::new('Not logged in to Azure: run `az login` (this script never logs in for you).', $ExitCodes.Subscription) }
    $acct = $json | ConvertFrom-Json
    if (-not (Test-SubscriptionMatch $acct.id $script:Config.subscriptionId)) {
        throw [DeployError]::new("The active Azure subscription is $($acct.id), the config expects $($script:Config.subscriptionId). Run 'az account set -s <id>'; nothing was changed.", $ExitCodes.Subscription)
    }
    if (-not (Test-SubscriptionMatch $acct.tenantId $script:Config.tenantId)) {
        throw [DeployError]::new("The active tenant is $($acct.tenantId), the config expects $($script:Config.tenantId).", $ExitCodes.Subscription)
    }
    if ($NeedGitHub -and (Invoke-Native -Name gh -Arguments @('auth', 'status') -AllowFailure).ExitCode -ne 0) {
        throw [DeployError]::new('gh is not logged in: run `gh auth login`.', $ExitCodes.GitHub)
    }
}

function Set-KubeEnv { $script:KubeEnv = @{ KUBECONFIG = $script:Config.kubeconfig } }

# ---- Init --------------------------------------------------------------------------------------------

function Invoke-InitPhase {
    Write-Step 'Init: write the git-ignored local config'
    $path = Get-ConfigPath
    $acct = (Invoke-Native -Name az -Arguments @('account', 'show', '--query', '{id:id, tenantId:tenantId, name:name}', '-o', 'json') -DryRunResult '{"id":"<subscription-id>","tenantId":"<tenant-id>","name":"<name>"}').Output | ConvertFrom-Json
    Write-Note "Active subscription: $($acct.name) ($($acct.id)), tenant $($acct.tenantId)"
    $suggest = (Invoke-Native -Name az -Arguments @('storage', 'account', 'list', '-g', 'chargeflow-tfstate-rg', '--query', '[0].name', '-o', 'tsv') -AllowFailure -DryRunResult '<storage-account>').Output
    if ($DryRun) { Write-Host "[dry-run] would ask for the state storage account (default '$suggest'), write $path" -ForegroundColor Yellow; return }
    $storage = Read-Host "State storage account from azure-bootstrap.ps1 [$suggest]"
    if (-not $storage) { $storage = $suggest }
    $kubeDefault = Join-Path (Join-Path $HOME '.kube') 'chargeflow-azure.config'
    $kube = Read-Host "Separate kubeconfig file for this deployment [$kubeDefault]"
    if (-not $kube) { $kube = $kubeDefault }
    $cfg = [ordered]@{ subscriptionId = $acct.id; tenantId = $acct.tenantId; storageAccount = $storage; kubeconfig = $kube }
    $problems = Test-DeployConfig ([pscustomobject] $cfg)
    if ($problems.Count -gt 0) { throw [DeployError]::new("Not written:`n  - " + ($problems -join "`n  - "), $ExitCodes.Input) }
    if (Test-Path -LiteralPath $path) { Confirm-Action "$path exists and will be overwritten." 'overwrite' }
    ($cfg | ConvertTo-Json) | Set-Content -LiteralPath $path -Encoding utf8
    Write-Host "Wrote $path (no secrets; git-ignored). This subscription is now the only one the wrapper deploys to." -ForegroundColor Green
}

# ---- Terraform roots ---------------------------------------------------------------------------------

function Invoke-TerraformInit([string] $Dir, [string] $StateKey) {
    $tfArgs = @("-chdir=$Dir", 'init', '-input=false', '-no-color', '-reconfigure',
        "-backend-config=storage_account_name=$($script:Config.storageAccount)", '-backend-config=container_name=tfstate',
        "-backend-config=key=$StateKey", '-backend-config=use_azuread_auth=true', "-backend-config=tenant_id=$($script:Config.tenantId)")
    Invoke-Native -Name terraform -Arguments $tfArgs -Stream -Env @{ ARM_SUBSCRIPTION_ID = $script:Config.subscriptionId } | Out-Null
}

# plan, show the counts, confirm, apply, always delete the plan file. Returns $false when there was nothing to do.
function Invoke-TerraformApply([string] $Dir, [string[]] $ExtraArgs, [hashtable] $Env, [string] $ConfirmWord, [string] $Label) {
    $env2 = @{ ARM_SUBSCRIPTION_ID = $script:Config.subscriptionId } + $Env
    $planFile = Join-Path $Dir 'tfplan'
    try {
        $plan = Invoke-Native -Name terraform -Arguments (@("-chdir=$Dir", 'plan', '-input=false', '-no-color', '-out', 'tfplan') + $ExtraArgs) -Stream -Env $env2 `
            -DryRunResult 'Plan: <n> to add, <n> to change, <n> to destroy.'
        if ($DryRun) {
            Confirm-Action "Apply the $Label plan?" $ConfirmWord
            Invoke-Native -Name terraform -Arguments @("-chdir=$Dir", 'apply', '-input=false', '-no-color', 'tfplan') -Stream | Out-Null
            return $true
        }
        $counts = Get-PlanCounts $plan.Output
        if ($null -eq $counts) { throw [DeployError]::new('Could not read the plan summary; not applying.', $ExitCodes.Terraform) }
        if ($counts.Import + $counts.Add + $counts.Change + $counts.Destroy -eq 0) { Write-Host "$Label is up to date: nothing to apply." -ForegroundColor Green; return $false }
        Confirm-Action "Apply the $Label plan ($($counts.Import) to import, $($counts.Add) to add, $($counts.Change) to change, $($counts.Destroy) to destroy)?" $ConfirmWord
        $apply = Invoke-Native -Name terraform -Arguments @("-chdir=$Dir", 'apply', '-input=false', '-no-color', 'tfplan') -Stream -AllowFailure -Env $env2
        if ($apply.ExitCode -ne 0) {
            $why = if (Test-RbacWaitFailure ($apply.ErrorText + $apply.Output)) { ' This looks like a role assignment that had not propagated yet (docs/azure.md step 2): wait a few minutes and run the same phase again.' } else { ' Fix the error above and run the same phase again; it continues from the state.' }
            throw [DeployError]::new("terraform apply of $Label failed.$why", $ExitCodes.Terraform)
        }
        return $true
    } finally {
        if (-not $DryRun) { Remove-Item -LiteralPath $planFile -Force -ErrorAction SilentlyContinue }
    }
}

# ---- Foundation --------------------------------------------------------------------------------------

# Who may reach the AKS API server (it is public, and local accounts are enabled, ADR 0015). Returns the
# environment for terraform: TF_VAR_aks_authorized_ip_ranges, or nothing when terraform.tfvars decides or the
# operator chose -AllowAnyApiServerIp. Every later run from another address updates the ranges in the plan
# (shown as a change before the apply).
function Get-ApiServerRangesEnv([string] $TfvarsText) {
    if (Test-TfvarsSetsApiServerRanges $TfvarsText) {
        if ($ApiServerIp.Count -gt 0) { throw [DeployError]::new('terraform.tfvars sets aks_authorized_ip_ranges and -ApiServerIp was given: keep one of the two.', $ExitCodes.Input) }
        Write-Note 'AKS API server ranges: as set in terraform.tfvars.'
        return @{}
    }
    if ($AllowAnyApiServerIp) {
        if ($ApiServerIp.Count -gt 0) { throw [DeployError]::new('-AllowAnyApiServerIp and -ApiServerIp cannot be combined.', $ExitCodes.Input) }
        Write-Host 'AKS API server ranges: none (-AllowAnyApiServerIp). The API server is reachable from the whole internet; only its credentials protect it.' -ForegroundColor Yellow
        return @{ TF_VAR_aks_authorized_ip_ranges = '[]' }
    }
    $ranges = @()
    if ($ApiServerIp.Count -gt 0) {
        foreach ($v in @($ApiServerIp | ForEach-Object { $_ -split ',' } | Where-Object { $_.Trim() })) {
            $r = ConvertTo-ApiServerRange $v
            if (-not $r) { throw [DeployError]::new("-ApiServerIp '$v' is not a public IPv4 address or CIDR with a prefix of /8 to /32.", $ExitCodes.Input) }
            $ranges += $r
        }
    } elseif ($DryRun) {
        Write-Host '[dry-run] would look up this machine''s public IPv4 at https://api.ipify.org' -ForegroundColor Yellow
        $ranges = @('<your public IPv4>/32')
    } else {
        $ip = $null
        try { $ip = ([string] (Invoke-RestMethod -Uri 'https://api.ipify.org' -TimeoutSec 15)).Trim() } catch { }
        if (-not (Test-PublicIPv4 $ip)) {
            throw [DeployError]::new('Could not determine this machine''s public IPv4 (https://api.ipify.org). Pass it with -ApiServerIp <address>, set aks_authorized_ip_ranges in deploy/terraform/terraform.tfvars, or use -AllowAnyApiServerIp to leave the API server open.', $ExitCodes.Input)
        }
        $ranges = @("$ip/32")
    }
    Write-Note "AKS API server ranges: $($ranges -join ', ') (kubectl, the addons root and the teardown must run from there; -ApiServerIp or terraform.tfvars to change)."
    return @{ TF_VAR_aks_authorized_ip_ranges = (Format-RangesTfVar $ranges) }
}

function Invoke-FoundationPhase {
    Write-Step 'Foundation: terraform deploy/terraform (about 10 minutes)'
    Assert-Preflight -NeedGitHub
    Invoke-TerraformInit $FoundationDir 'chargeflow.tfstate'
    $tfvars = Join-Path $FoundationDir 'terraform.tfvars'
    if (-not (Test-Path $tfvars)) { Write-Host "Note: $tfvars does not exist; Terraform uses the variable defaults (westeurope, Standard_D2s_v5). See deploy/terraform/demo.tfvars.example." -ForegroundColor Yellow }
    $tfvarsText = if (Test-Path $tfvars) { Get-Content -Raw -LiteralPath $tfvars } else { '' }
    Invoke-TerraformApply $FoundationDir @() (Get-ApiServerRangesEnv $tfvarsText) 'apply' 'foundation' | Out-Null

    Write-Step 'GitHub repository variables'
    $values = [ordered]@{
        AZURE_CLIENT_ID       = Get-TfOutput $FoundationDir 'github_oidc_client_id'
        AZURE_TENANT_ID       = Get-TfOutput $FoundationDir 'tenant_id'
        AZURE_SUBSCRIPTION_ID = Get-TfOutput $FoundationDir 'subscription_id'
        ACR_LOGIN_SERVER      = Get-TfOutput $FoundationDir 'acr_login_server'
    }
    foreach ($name in $values.Keys) {
        Invoke-Native -Name gh -Arguments (@('variable', 'set', $name, '--body', $values[$name]) + (Get-RepoArgs)) | Out-Null
    }

    Write-Step 'AKS credentials into a separate kubeconfig'
    $kubeDir = Split-Path -Parent $script:Config.kubeconfig
    if (-not $DryRun -and $kubeDir -and -not (Test-Path $kubeDir)) { New-Item -ItemType Directory -Path $kubeDir | Out-Null }
    Invoke-Native -Name az -Arguments @('aks', 'get-credentials', '-g', (Get-TfOutput $FoundationDir 'resource_group'), '-n', (Get-TfOutput $FoundationDir 'aks_name'),
        '--file', $script:Config.kubeconfig, '--overwrite-existing') | Out-Null
    Invoke-Native -Name kubectl -Arguments @('get', 'nodes') -Stream -Env $script:KubeEnv -DryRunResult '<nodes>' | Out-Null
}

# ---- Secrets (the human-only step) -------------------------------------------------------------------

function Read-HiddenToken([string] $Prompt) {
    for ($i = 0; $i -lt 3; $i++) {
        $secure = Read-Host -AsSecureString $Prompt
        $plain = [System.Net.NetworkCredential]::new('', $secure).Password
        if (Test-TokenShape $plain) { return $plain }
        Write-Host "Rejected (value not shown): at least $MinTokenLength characters, no spaces or tabs, at least $MinTokenDistinctChars different characters. Let the password manager generate 43+ random characters. Try again." -ForegroundColor Yellow
    }
    throw [DeployError]::new('No usable token entered.', $ExitCodes.Input)
}

function Invoke-SecretsPhase {
    Write-Step 'Secrets: the four operator-made Key Vault secrets'
    Assert-Preflight
    $kv = Get-TfOutput $FoundationDir 'key_vault_name'
    $listed = (Invoke-Native -Name az -Arguments @('keyvault', 'secret', 'list', '--vault-name', $kv, '--query', '[].name', '-o', 'tsv') -DryRunResult '').Output
    $have = @($listed -split '\s+' | Where-Object { $_ })
    $operator = [ordered]@{
        'api-token-sha256'  = 'operator token (roles admin,read; from the password manager)'
        'ocpi-token-sha256' = 'OCPI partner token (from the password manager)'
        'demo-token-sha256' = 'demo token, read-only (from the password manager)'
    }
    $todo = @($operator.Keys | Where-Object { $RotateSecrets -or ($have -notcontains $_) })
    $needSeed = $RotateSecrets -or ($have -notcontains 'simulator-seed')

    if ($DryRun) {
        foreach ($n in $operator.Keys) { Write-Host "[dry-run] would prompt (hidden) for: $($operator[$n]) -> az keyvault secret set --vault-name $kv --name $n --value ***" -ForegroundColor Yellow }
        Write-Host "[dry-run] would generate simulator-seed in memory and PUT https://$kv.vault.azure.net/secrets/simulator-seed (body ***) with a data-plane token ***" -ForegroundColor Yellow
    } else {
        $tokens = @{}; $seed = $null; $access = $null
        try {
            foreach ($n in $todo) { $tokens[$n] = Read-HiddenToken ('Paste the ' + $operator[$n]); Register-Secret $tokens[$n] }
            if (@($tokens.Values | Select-Object -Unique).Count -ne $tokens.Count) {
                throw [DeployError]::new('Two of the tokens are identical (the demo token must differ from the operator token). Nothing was stored.', $ExitCodes.Input)
            }
            foreach ($n in $todo) {
                $hash = Get-Sha256Hex $tokens[$n]; Register-Secret $hash
                for ($attempt = 1; $attempt -le 4; $attempt++) {
                    $r = Invoke-Native -Name az -Arguments @('keyvault', 'secret', 'set', '--vault-name', $kv, '--name', $n, '--value', $hash, '--output', 'none') -AllowFailure
                    if ($r.ExitCode -eq 0) { break }
                    if ($attempt -eq 4 -or -not (Test-RbacWaitFailure $r.ErrorText)) { throw [DeployError]::new("Could not store ${n}: $(Hide-Secret $r.ErrorText $script:Secrets.ToArray())", $ExitCodes.Secrets) }
                    Write-Host 'Key Vault role not propagated yet, retrying in 30 s...'; Start-Sleep -Seconds 30
                }
            }
            if ($needSeed) {
                $seed = New-SimulatorSeed; Register-Secret $seed
                $access = (Invoke-Native -Name az -Arguments @('account', 'get-access-token', '--resource', 'https://vault.azure.net', '--query', 'accessToken', '-o', 'tsv')).Output; Register-Secret $access
                try {
                    Invoke-RestMethod -Method Put -Uri "https://$kv.vault.azure.net/secrets/simulator-seed?api-version=7.4" -Headers @{ Authorization = "Bearer $access" } `
                        -ContentType 'application/json' -Body (@{ value = $seed } | ConvertTo-Json) | Out-Null
                } catch {
                    $status = if ($_.Exception.PSObject.Properties['Response'] -and $_.Exception.Response) { [int] $_.Exception.Response.StatusCode } else { 0 }
                    throw [DeployError]::new("Could not store simulator-seed (HTTP status $status).", $ExitCodes.Secrets)
                }
            }
        } finally {
            $tokens.Clear(); $seed = $null; $access = $null; $script:Secrets.Clear()
        }
    }
    $afterText = (Invoke-Native -Name az -Arguments @('keyvault', 'secret', 'list', '--vault-name', $kv, '--query', '[].name', '-o', 'tsv') -DryRunResult ((Get-KeyVaultSecretNames) -join "`n")).Output
    $after = @($afterText -split '\s+' | Where-Object { $_ })
    $missing = @(Get-KeyVaultSecretNames | Where-Object { $after -notcontains $_ })
    if ($missing.Count -gt 0) { throw [DeployError]::new("Key Vault $kv still lacks: $($missing -join ', ')", $ExitCodes.Secrets) }
    if ($after -contains 'db-password') {
        throw [DeployError]::new("Key Vault $kv still holds db-password, which every service pod can read: apply the foundation again (ADR 0022 moves it to the db-admin vault).", $ExitCodes.Secrets)
    }
    Write-Host "Key Vault $kv holds all eleven secrets and no db-password (names checked, no values read)." -ForegroundColor Green
    $dbkv = Get-TfOutput $FoundationDir 'db_admin_key_vault_name'
    $adminText = (Invoke-Native -Name az -Arguments @('keyvault', 'secret', 'list', '--vault-name', $dbkv, '--query', '[].name', '-o', 'tsv') -DryRunResult ((Get-DbAdminKeyVaultSecretNames) -join "`n")).Output
    $adminHave = @($adminText -split '\s+' | Where-Object { $_ })
    $adminMissing = @(Get-DbAdminKeyVaultSecretNames | Where-Object { $adminHave -notcontains $_ })
    if ($adminMissing.Count -gt 0) { throw [DeployError]::new("Key Vault $dbkv still lacks: $($adminMissing -join ', ') (written by the foundation apply)", $ExitCodes.Secrets) }
    Write-Host "Key Vault $dbkv (db-roles Job only) holds its six secrets (names checked, no values read)." -ForegroundColor Green
}

# ---- Addons ------------------------------------------------------------------------------------------

function Invoke-AddonsPhase {
    Write-Step 'Addons: ingress controller check, then terraform deploy/terraform/addons'
    Assert-Preflight
    $jp = 'jsonpath={.spec.controllerNamePrefix}/{.spec.ingressClassName}'
    $expected = 'nginx/webapprouting.kubernetes.azure.com'
    $seen = ''
    for ($i = 0; $i -lt 10; $i++) {
        $seen = (Invoke-Native -Name kubectl -Arguments @('get', 'nginxingresscontroller', 'default', '-o', $jp) -AllowFailure -Env $script:KubeEnv -DryRunResult $expected).Output
        if ($seen) { break }
        Write-Host 'NginxIngressController default not there yet (the add-on creates it), waiting 30 s...'; Start-Sleep -Seconds 30
    }
    if ($seen -cne $expected) {
        throw [DeployError]::new("NginxIngressController default is '$seen', expected '$expected'. The addons apply would overwrite it (force_conflicts): edit kubernetes_manifest.default_ingress_controller in deploy/terraform/addons/main.tf first (docs/azure.md step 5).", $ExitCodes.IngressMismatch)
    }
    Write-Host "NginxIngressController default: $seen" -ForegroundColor Green

    $email = $env:TF_VAR_acme_email
    if (-not $email -and -not $DryRun) { $email = Read-Host 'ACME contact email (not written anywhere; or set TF_VAR_acme_email)' }
    if (-not $DryRun -and $email -cnotmatch '^[^@\s]+@[^@\s]+\.[^@\s]+$') { throw [DeployError]::new('The ACME email is missing or not an email address.', $ExitCodes.Input) }
    $addonsVars = Join-Path $AddonsDir 'terraform.tfvars'
    if ((Test-Path $addonsVars) -and (Select-String -Path $addonsVars -Pattern '^\s*acme_email' -Quiet)) {
        Write-Host "Warning: $addonsVars sets acme_email, which takes precedence over TF_VAR_acme_email; make sure it is not a placeholder." -ForegroundColor Yellow
    }
    Invoke-TerraformInit $AddonsDir 'chargeflow-addons.tfstate'
    $emailEnv = if ($DryRun) { @{} } else { @{ TF_VAR_acme_email = $email } }
    Invoke-TerraformApply $AddonsDir @('-var', "state_storage_account_name=$($script:Config.storageAccount)", '-var', 'acme_server=production') $emailEnv 'apply' 'addons' | Out-Null
    Write-Host "Ingress host: $(Get-TfOutput $AddonsDir 'ingress_host')" -ForegroundColor Green
}

# ---- Images ------------------------------------------------------------------------------------------

function Invoke-ImagesPhase {
    Write-Step 'Images: re-run the latest "Images and cluster" workflow on main (about 7 minutes)'
    Assert-Preflight -NeedGitHub
    $acr = Get-TfOutput $FoundationDir 'acr_name'
    $repos = (Invoke-Native -Name az -Arguments @('acr', 'repository', 'list', '-n', $acr, '-o', 'tsv') -AllowFailure -DryRunResult '').Output
    if ($repos -and -not $Force) { Write-Host "ACR $acr already holds images; skipping the workflow (use -Force to re-run anyway)." -ForegroundColor Green; return }
    $repo = Get-RepoArgs
    $runs = (Invoke-Native -Name gh -Arguments (@('run', 'list', '--workflow', 'images.yml', '--branch', 'main', '--limit', '1', '--json', 'databaseId,status,conclusion,url') + $repo) `
        -DryRunResult '[{"databaseId":0,"status":"completed","conclusion":"failure","url":"<url>"}]').Output | ConvertFrom-Json
    if (@($runs).Count -eq 0) { throw [DeployError]::new('No run of images.yml on main to re-run: push a commit to main instead.', $ExitCodes.GitHub) }
    $id = [string] @($runs)[0].databaseId
    Invoke-Native -Name gh -Arguments (@('run', 'rerun', $id) + $repo) | Out-Null
    if ($DryRun) { Write-Host "[dry-run] would poll 'gh run view $id --json status,conclusion,url' every 30 s for up to 25 minutes" -ForegroundColor Yellow; return }
    $deadline = (Get-Date).AddMinutes(25); $sawRunning = $false; $polls = 0
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 30; $polls++
        $v = (Invoke-Native -Name gh -Arguments (@('run', 'view', $id, '--json', 'status,conclusion,url') + $repo)).Output | ConvertFrom-Json
        if ($v.status -ne 'completed') { $sawRunning = $true; Write-Host "  workflow: $($v.status)"; continue }
        if (-not $sawRunning -and $polls -lt 3) { continue }   # the previous attempt can still show as completed for a moment after the re-run request
        if ($v.conclusion -eq 'success') { Write-Host 'Images built and promoted (the promote job committed deploy/azure/image-tag.yaml).' -ForegroundColor Green; return }
        throw [DeployError]::new("The workflow finished with '$($v.conclusion)': $($v.url)`nAADSTS700016 in the log means the four GitHub variables name a deleted app registration: run -Phase Foundation again.", $ExitCodes.CiFailed)
    }
    throw [DeployError]::new('The workflow did not finish within 25 minutes.', $ExitCodes.WaitTimeout)
}

# ---- Wait --------------------------------------------------------------------------------------------

function Invoke-WaitPhase {
    Write-Step "Wait: deployments and the Let's Encrypt certificate (Argo CD rolls the pods within about 3 minutes of the promote commit; the certificate takes 6 to 7 minutes)"
    Assert-Preflight
    if ($DryRun) {
        Write-Host '[dry-run] would poll every 30 s for up to 30 minutes: all deployments in chargeflow ready, certificate chargeflow-tls Ready True' -ForegroundColor Yellow
        Invoke-Native -Name kubectl -Arguments @('-n', 'chargeflow', 'get', 'deployments', '-o', 'json') -Env $script:KubeEnv | Out-Null
        Invoke-Native -Name kubectl -Arguments @('-n', 'chargeflow', 'get', 'certificate', 'chargeflow-tls', '-o', 'jsonpath={.status.conditions[?(@.type=="Ready")].status}') -Env $script:KubeEnv | Out-Null
        return
    }
    $start = Get-Date; $deadline = $start.AddMinutes(30); $podsOk = $false; $certOk = $false
    while ((Get-Date) -lt $deadline -and -not ($podsOk -and $certOk)) {
        if (-not $podsOk) {
            $j = (Invoke-Native -Name kubectl -Arguments @('-n', 'chargeflow', 'get', 'deployments', '-o', 'json') -AllowFailure -Env $script:KubeEnv).Output
            if ($j) { $podsOk = Test-DeploymentsReady $j }
        }
        if (-not $certOk) {
            $c = (Invoke-Native -Name kubectl -Arguments @('-n', 'chargeflow', 'get', 'certificate', 'chargeflow-tls', '-o', 'jsonpath={.status.conditions[?(@.type=="Ready")].status}') -AllowFailure -Env $script:KubeEnv).Output
            $certOk = ($c -eq 'True')
        }
        Write-Host ('  {0} min: deployments ready={1}, certificate ready={2}' -f [int]((Get-Date) - $start).TotalMinutes, $podsOk, $certOk)
        if (-not ($podsOk -and $certOk)) { Start-Sleep -Seconds 30 }
    }
    if (-not ($podsOk -and $certOk)) {
        throw [DeployError]::new("Not ready after 30 minutes (deployments=$podsOk, certificate=$certOk). See docs/azure.md, Diagnostics. 'Insufficient cpu' during a rollout is normal for a minute or two on the small nodes; a stuck certificate: kubectl -n chargeflow describe certificate chargeflow-tls.", $ExitCodes.WaitTimeout)
    }
    Write-Host 'All deployments are ready and the certificate is issued.' -ForegroundColor Green
}

# ---- Info --------------------------------------------------------------------------------------------

function Invoke-InfoPhase {
    Write-Step 'Info'
    $h = Get-TfOutput $AddonsDir 'ingress_host'
    Write-Host "Ingress host : $h"
    Write-Host "Dashboard    : https://$h/   (token form: type the DEMO token)"
    Write-Host "Kubeconfig   : $($script:Config.kubeconfig)   (set `$env:KUBECONFIG to it for your own kubectl)"
    Write-Host ''
    Write-Host 'Next (runbook steps 8 and 10; Docker Desktop must be running for the k6 smoke run):'
    Write-Host "  `$h = '$h'"
    Write-Host '  $apiToken = [Net.NetworkCredential]::new('''', (Read-Host -AsSecureString ''operator token'')).Password'
    Write-Host '  $env:CHARGEFLOW_API_TOKEN = $apiToken'
    Write-Host '  $env:CHARGEFLOW_STATION_SECRET = (Invoke-RestMethod -Method Put -Uri "https://$h/admin/stations/CF-004/credential" -Headers @{ Authorization = "Bearer $apiToken" }).secret'
    Write-Host '  # also set $env:CHARGEFLOW_OCPI_TOKEN and $env:CHARGEFLOW_DEMO_TOKEN the same way, then:'
    Write-Host '  pwsh scripts/azure-smoke.ps1 -Host $h -StationId CF-004 -SimulatorRunning'
    Write-Host ''
    Write-Host 'Tear it down afterwards with: pwsh scripts/azure-deploy.ps1 -Destroy'
}

# ---- Destroy -----------------------------------------------------------------------------------------

function Invoke-FoundationDestroyWatched([string[]] $DestroyArgs, [string] $Rg, [string] $Aks, [hashtable] $TfEnv) {
    foreach ($k in $TfEnv.Keys) { [Environment]::SetEnvironmentVariable($k, [string] $TfEnv[$k]) }
    $intervened = $false
    for ($attempt = 1; $attempt -le 3; $attempt++) {
        Write-Host ('> ' + (Format-Command 'terraform' $DestroyArgs @())) -ForegroundColor DarkGray
        $quoted = $DestroyArgs | ForEach-Object { if ($_ -match '\s') { '"' + $_ + '"' } else { $_ } }   # Start-Process does not quote for us
        $proc = Start-Process -FilePath terraform -ArgumentList $quoted -NoNewWindow -PassThru
        $null = $proc.Handle
        $start = Get-Date; $lastAction = [datetime]::MinValue
        while (-not $proc.HasExited) {
            Start-Sleep -Seconds 30
            $state = (Invoke-Native -Name az -Arguments @('aks', 'show', '-g', $Rg, '-n', $Aks, '--query', 'provisioningState', '-o', 'tsv') -AllowFailure).Output
            $minutes = ((Get-Date) - $start).TotalMinutes
            $action = Resolve-DestroyAction $state $minutes $DestroyWatchMinutes
            if ($action -in @('CancelUpgrade', 'CancelUpgradeAndDelete') -and ((Get-Date) - $lastAction).TotalMinutes -ge 5) {
                $lastAction = Get-Date; $intervened = $true
                Write-Host "AKS state '$state' after $([int]$minutes) min: cancelling the platform rolling upgrade (docs/azure.md, Teardown 2)." -ForegroundColor Yellow
                $mc = (Invoke-Native -Name az -Arguments @('aks', 'show', '-g', $Rg, '-n', $Aks, '--query', 'nodeResourceGroup', '-o', 'tsv') -AllowFailure).Output
                if ($mc) {
                    $vmss = (Invoke-Native -Name az -Arguments @('vmss', 'list', '-g', $mc, '--query', '[0].name', '-o', 'tsv') -AllowFailure).Output
                    if ($vmss) { Invoke-Native -Name az -Arguments @('vmss', 'rolling-upgrade', 'cancel', '-g', $mc, '-n', $vmss) -AllowFailure | Out-Null }
                }
                if ($action -eq 'CancelUpgradeAndDelete') { Invoke-Native -Name az -Arguments @('aks', 'delete', '-g', $Rg, '-n', $Aks, '--yes', '--no-wait') -AllowFailure | Out-Null }
            }
        }
        if ($proc.ExitCode -eq 0) { Write-Host 'Foundation destroyed.' -ForegroundColor Green; return }
        if (-not $intervened -or $attempt -eq 3) { break }
        Write-Host "terraform destroy exited with $($proc.ExitCode) after the rolling-upgrade cancel; running it again (attempt $($attempt + 1) of 3)." -ForegroundColor Yellow
    }
    throw [DeployError]::new('terraform destroy of the foundation did not finish. Check `az aks show` and run -Destroy again; it continues from the state. The GitHub variables were NOT deleted yet.', $ExitCodes.Teardown)
}

function Invoke-DestroyPhase {
    Write-Step 'Destroy: addons first, then the foundation, then the GitHub variables'
    Assert-Preflight -NeedGitHub
    Invoke-TerraformInit $FoundationDir 'chargeflow.tfstate'
    $rg = Get-TfOutput $FoundationDir 'resource_group' -Optional
    $aks = Get-TfOutput $FoundationDir 'aks_name' -Optional
    if (-not $rg) { $rg = 'chargeflow-rg'; Write-Host "No foundation outputs (already destroyed, or not initialised): assuming $rg." -ForegroundColor Yellow }
    if (-not $aks) { $aks = 'chargeflow-aks' }
    Confirm-Action "This destroys EVERYTHING in $rg (cluster, databases and their backups, Redis, Event Hubs, ACR images, vault)." $rg

    $acmeEmail = if ($env:TF_VAR_acme_email) { $env:TF_VAR_acme_email } else { 'destroy@example.invalid' }
    $tfEnv = @{ ARM_SUBSCRIPTION_ID = $script:Config.subscriptionId }
    Write-Step 'Addons destroy'
    Invoke-TerraformInit $AddonsDir 'chargeflow-addons.tfstate'
    $r = Invoke-Native -Name terraform -Arguments @("-chdir=$AddonsDir", 'destroy', '-input=false', '-no-color', '-auto-approve', '-var', "state_storage_account_name=$($script:Config.storageAccount)") `
        -Stream -AllowFailure -Env ($tfEnv + @{ TF_VAR_acme_email = $acmeEmail })
    if ($r.ExitCode -ne 0) {
        $state = (Invoke-Native -Name az -Arguments @('aks', 'show', '-g', $rg, '-n', $aks, '--query', 'provisioningState', '-o', 'tsv') -AllowFailure).Output
        if ($state) { throw [DeployError]::new('Addons destroy failed while the cluster still exists. Fix it and run -Destroy again.', $ExitCodes.Teardown) }
        Write-Host 'Addons destroy failed but the cluster is already gone: continuing (an addons state file may remain in the state account).' -ForegroundColor Yellow
    }

    Write-Step 'Foundation destroy (about 10 minutes; watching the AKS state)'
    $destroyArgs = @("-chdir=$FoundationDir", 'destroy', '-input=false', '-no-color', '-auto-approve')
    if ($DryRun) {
        Write-Host ('> ' + (Format-Command 'terraform' $destroyArgs @())) -ForegroundColor DarkGray
        Write-Host "[dry-run] would run that in the background and, every 30 s: az aks show -g $rg -n $aks --query provisioningState -o tsv" -ForegroundColor Yellow
        Write-Host "[dry-run] after $DestroyWatchMinutes minutes in Deleting, or at once on Failed: az vmss rolling-upgrade cancel on the node resource group's scale set; on Failed also az aks delete --yes --no-wait" -ForegroundColor Yellow
    } else {
        Invoke-FoundationDestroyWatched $destroyArgs $rg $aks $tfEnv
    }

    Write-Step 'GitHub variables (otherwise every push to main fails at the Azure login with AADSTS700016)'
    foreach ($name in $GitHubVariables) {
        Invoke-Native -Name gh -Arguments (@('variable', 'delete', $name) + (Get-RepoArgs)) -AllowFailure | Out-Null
    }

    Write-Step 'What remains'
    $deleted = (Invoke-Native -Name az -Arguments @('keyvault', 'list-deleted', '--query', '[].name', '-o', 'tsv') -AllowFailure -DryRunResult '<vault>').Output
    Write-Host "  - the Terraform state storage account $($script:Config.storageAccount) in chargeflow-tfstate-rg (kept on purpose, costs almost nothing; remove with: az group delete -n chargeflow-tfstate-rg)"
    Write-Host "  - soft-deleted Key Vault(s): $(if ($deleted) { $deleted -replace '\s+', ', ' } else { 'none listed' }) (made with key_vault_purge_protection_enabled = false they can be purged: az keyvault purge --name <vault>)"
    Write-Host '  - the four GitHub repository variables were deleted; the next deployment (-Phase Foundation) sets them again.'
    Write-Host 'A destroyed demo costs nothing running apart from that small storage account.' -ForegroundColor Green
}

if ($SelfTest) {
    if (Invoke-SelfTest) { exit 0 } else { exit 3 }
}

# ---- main --------------------------------------------------------------------------------------------

try {
    if ($Destroy -and $Phase) { throw [DeployError]::new('-Destroy and -Phase cannot be combined.', $ExitCodes.Input) }
    if (-not $Destroy -and -not $Phase) { throw [DeployError]::new("Choose -Phase Init|Foundation|Secrets|Addons|Images|Wait|Info|All, or -Destroy. See: Get-Help $PSCommandPath -Detailed", $ExitCodes.Input) }
    if ($DryRun) { Write-Host 'DRY RUN: printing every command with secrets masked, running none of them.' -ForegroundColor Yellow }
    if ($Phase -eq 'Init') { Invoke-InitPhase; exit 0 }
    $script:Config = Read-DeployConfig
    Set-KubeEnv
    if ($Destroy) { Invoke-DestroyPhase; exit 0 }
    $phases = if ($Phase -eq 'All') { @('Foundation', 'Secrets', 'Addons', 'Images', 'Wait', 'Info') } else { @($Phase) }
    foreach ($p in $phases) { & "Invoke-${p}Phase" }
    exit 0
} catch [DeployError] {
    Write-Host ''
    Write-Host (Hide-Secret $_.Exception.Message $script:Secrets.ToArray()) -ForegroundColor Red
    exit $_.Exception.Code
} catch {
    Write-Host ''
    Write-Host (Hide-Secret "Unexpected error: $($_.Exception.Message)" $script:Secrets.ToArray()) -ForegroundColor Red
    exit 1
}
