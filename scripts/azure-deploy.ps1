#Requires -Version 7.4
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
    [int] $DestroyWatchMinutes = 15
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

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

# The three tokens come from a password manager: 32+ characters of letters, digits, '-' and '_'.
function Test-TokenShape([string] $Token) {
    return (-not [string]::IsNullOrEmpty($Token)) -and ($Token -cmatch '^[A-Za-z0-9_-]{32,}$')
}

# The Key Vault names the chart mounts: the first three are written by Terraform, the other four are operator-made.
function Get-KeyVaultSecretNames {
    return @('db-password', 'redis-key', 'kafka-jaas', 'api-token-sha256', 'ocpi-token-sha256', 'demo-token-sha256', 'simulator-seed')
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
    $m = [regex]::Match($PlanText, 'Plan: (\d+) to add, (\d+) to change, (\d+) to destroy')
    if ($m.Success) { return @{ Add = [int] $m.Groups[1].Value; Change = [int] $m.Groups[2].Value; Destroy = [int] $m.Groups[3].Value } }
    if ($PlanText -match 'No changes\.') { return @{ Add = 0; Change = 0; Destroy = 0 } }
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

    Assert 'token shape accepts 43 base64url chars' (Test-TokenShape ('Ab1-_' * 9).Substring(0, 43))
    Assert 'token shape rejects short' (-not (Test-TokenShape 'short'))
    Assert 'token shape rejects whitespace' (-not (Test-TokenShape ('a' * 40 + ' b')))
    Assert 'token shape rejects empty and null' ((-not (Test-TokenShape '')) -and (-not (Test-TokenShape $null)))

    Assert 'Hide-Secret removes the secret and its base64' ((Hide-Secret 'a=s3cr3t b=czNjcjN0 c=x' @('s3cr3t', '', $null)) -ceq 'a=*** b=*** c=x')
    Assert 'Format-Command quotes and masks' ((Format-Command 'az' @('keyvault', 'secret', 'set', '--value', 'abc def') @('abc def')) -ceq 'az keyvault secret set --value ***')
    Assert 'Format-Command quotes spaces' ((Format-Command 'gh' @('variable', 'set', 'X', '--body', 'a b') @()) -ceq 'gh variable set X --body "a b"')

    $good = [pscustomobject]@{
        subscriptionId = '11111111-2222-3333-4444-555555555555'; tenantId = 'cf59e93f-3794-4cc0-ae0f-1d6675ebe042'
        storageAccount = 'chargeflowtfabc123'; kubeconfig = (Join-Path $HOME '.kube\chargeflow-azure.config')
    }
    Assert 'config: good one has no problems' ((Test-DeployConfig $good).Count -eq 0)
    $bad = $good.PSObject.Copy(); $bad.storageAccount = '<account>'
    Assert 'config: placeholder storage account is a problem' ((Test-DeployConfig $bad).Count -eq 1)
    $bad = $good.PSObject.Copy(); $bad.tenantId = 'nope'
    Assert 'config: bad tenant id is a problem' ((Test-DeployConfig $bad).Count -eq 1)
    $bad = $good.PSObject.Copy(); $bad.kubeconfig = (Join-Path $HOME '.kube\config')
    Assert 'config: the default kubeconfig is refused' ((Test-DeployConfig $bad).Count -eq 1)
    Assert 'config: missing property is a problem' ((Test-DeployConfig ([pscustomobject]@{ tenantId = $good.tenantId })).Count -ge 3)
    Assert 'kubeconfig guard: relative path to ~/.kube/config refused' (-not (Test-KubeconfigPath (Join-Path $HOME '.kube/../.kube/config')))
    Assert 'kubeconfig guard: separate file accepted' (Test-KubeconfigPath (Join-Path $HOME '.kube\cf.config'))

    Assert 'subscription match, case-insensitive' (Test-SubscriptionMatch 'ABC' 'abc')
    Assert 'subscription mismatch' (-not (Test-SubscriptionMatch 'abc' 'abd'))
    Assert 'subscription match needs a value' (-not (Test-SubscriptionMatch '' ''))

    $c = Get-PlanCounts "Plan: 3 to add, 1 to change, 0 to destroy.`n"
    Assert 'plan counts' (($c.Add -eq 3) -and ($c.Change -eq 1) -and ($c.Destroy -eq 0))
    $c = Get-PlanCounts "No changes. Your infrastructure matches the configuration."
    Assert 'plan counts: no changes' (($c.Add -eq 0) -and ($c.Change -eq 0) -and ($c.Destroy -eq 0))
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
    Assert 'seven secret names, three written by terraform' (((Get-KeyVaultSecretNames).Count -eq 7) -and ((Get-KeyVaultSecretNames).Contains('simulator-seed')))

    Assert 'exit codes are distinct' ((@($ExitCodes.Values | Select-Object -Unique)).Count -eq $ExitCodes.Count)

    if ($script:selfTestFailures -gt 0) {
        Write-Host "SELF-TEST FAILED: $($script:selfTestFailures) of $($script:selfTestCount) checks" -ForegroundColor Red
        return $false
    }
    Write-Host "SELF-TEST PASSED: $($script:selfTestCount) checks" -ForegroundColor Green
    return $true
}

if ($SelfTest) {
    if (Invoke-SelfTest) { exit 0 } else { exit 3 }
}
