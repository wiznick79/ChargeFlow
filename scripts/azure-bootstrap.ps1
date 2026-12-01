#Requires -Version 7.4

<#
.SYNOPSIS
    Creates the Azure Storage account that holds the Terraform state of deploy/terraform, and prints the
    `terraform init -backend-config=...` flags for it.

.DESCRIPTION
    Run once per subscription, before the first `terraform init` (deploy/terraform/README.md). Needs
    pwsh 7.4+ (the same minimum as scripts/azure-smoke.ps1, so the runbook docs/azure.md has one
    PowerShell prerequisite) and the az CLI, logged in (`az login`, then `az account set -s <subscription>`); it refuses
    to run when `az account show` fails. Idempotent: re-running reuses what exists.

      1. resource group <prefix>-tfstate-rg (separate from the cluster's group, so `terraform destroy`
         never takes the state with it)
      2. storage account <prefix>tf<random> (reused if the group already holds one): StorageV2, LRS,
         HTTPS only, TLS 1.2 minimum, public blob access off, shared-key access off (the backend uses
         Entra ID, `use_azuread_auth = true`, and never needs an account key), blob versioning and
         30 days of soft delete so an overwritten or deleted state can be recovered
      3. Storage Blob Data Contributor for the caller (user or service principal) on that account
      4. blob container tfstate (retried while the role assignment propagates)
      5. prints the backend flags; nothing is written to the repository

    -DryRun prints every az command without running any of them (and without the login check), with
    placeholders for values only Azure knows. That is how the script is exercised without credentials.

.EXAMPLE
    pwsh scripts/azure-bootstrap.ps1 -DryRun
.EXAMPLE
    pwsh scripts/azure-bootstrap.ps1 -Location westeurope -NamePrefix chargeflow
#>
[CmdletBinding()]
param(
    [string] $Location = 'westeurope',
    [ValidatePattern('^[a-z][a-z0-9-]{1,10}[a-z0-9]$')]
    [string] $NamePrefix = 'chargeflow',
    [string] $ResourceGroup = '',
    [ValidatePattern('^$|^[a-z0-9]{3,24}$')]
    [string] $StorageAccount = '',
    [string] $Container = 'tfstate',
    [string] $StateKey = 'chargeflow.tfstate',
    [switch] $DryRun
)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

if (-not $ResourceGroup) { $ResourceGroup = "$NamePrefix-tfstate-rg" }

function Format-AzCommand([string[]] $AzArgs) {
    $quoted = $AzArgs | ForEach-Object { if ($_ -match '[\s"]') { '"' + ($_ -replace '"', '\"') + '"' } else { $_ } }
    return 'az ' + ($quoted -join ' ')
}

# Runs az (or only prints it with -DryRun) and returns its trimmed stdout; throws on a non-zero exit.
function Invoke-Az {
    param(
        [Parameter(Mandatory)] [string[]] $AzArgs,
        [string] $DryRunResult = '',
        [switch] $AllowFailure
    )
    Write-Host ('> ' + (Format-AzCommand $AzArgs)) -ForegroundColor DarkGray
    if ($DryRun) { return $DryRunResult }
    $out = & az @AzArgs 2>&1
    if ($LASTEXITCODE -ne 0) {
        if ($AllowFailure) { return $null }
        throw "az failed (exit $LASTEXITCODE): $(Format-AzCommand $AzArgs)`n$($out -join "`n")"
    }
    return (($out | Where-Object { $_ -is [string] }) -join "`n").Trim()
}

# --- 0. preconditions -------------------------------------------------------------------------------
if ($DryRun) {
    Write-Host 'DRY RUN: printing az commands, running none of them.' -ForegroundColor Yellow
    $account = [pscustomobject]@{ id = '<subscription-id>'; tenantId = '<tenant-id>'; userName = '<you>'; userType = 'user' }
} else {
    if (-not (Get-Command az -ErrorAction SilentlyContinue)) {
        throw 'The az CLI is not installed (https://learn.microsoft.com/cli/azure/install-azure-cli).'
    }
    $json = Invoke-Az -AzArgs @('account', 'show', '--query', '{id:id, tenantId:tenantId, userName:user.name, userType:user.type}', '-o', 'json') -AllowFailure
    if (-not $json) {
        throw 'Not logged in: run `az login` and `az account set -s <subscription>` first. This script never logs in for you.'
    }
    $account = $json | ConvertFrom-Json
}
Write-Host "Subscription $($account.id), tenant $($account.tenantId), caller $($account.userName) ($($account.userType))"

# --- 1. resource group ------------------------------------------------------------------------------
Invoke-Az -AzArgs @('group', 'create', '--name', $ResourceGroup, '--location', $Location,
    '--tags', "project=$NamePrefix", 'purpose=terraform-state', '-o', 'none') | Out-Null

# --- 2. storage account -----------------------------------------------------------------------------
if (-not $StorageAccount) {
    $existing = Invoke-Az -AzArgs @('storage', 'account', 'list', '--resource-group', $ResourceGroup,
        '--query', '[0].name', '-o', 'tsv') -DryRunResult ''
    if ($existing) {
        $StorageAccount = $existing
        Write-Host "Reusing storage account $StorageAccount"
    } else {
        $alphabet = 'abcdefghijklmnopqrstuvwxyz0123456789'.ToCharArray()
        $random = -join (1..6 | ForEach-Object { $alphabet | Get-Random })
        $StorageAccount = (($NamePrefix -replace '-', '') + 'tf' + $random)
        if ($StorageAccount.Length -gt 24) { $StorageAccount = $StorageAccount.Substring(0, 24) }
    }
}

Invoke-Az -AzArgs @('storage', 'account', 'create',
    '--name', $StorageAccount, '--resource-group', $ResourceGroup, '--location', $Location,
    '--sku', 'Standard_LRS', '--kind', 'StorageV2',
    '--https-only', 'true', '--min-tls-version', 'TLS1_2',
    '--allow-blob-public-access', 'false', '--allow-shared-key-access', 'false',
    '--tags', "project=$NamePrefix", 'purpose=terraform-state', '-o', 'none') | Out-Null

Invoke-Az -AzArgs @('storage', 'account', 'blob-service-properties', 'update',
    '--account-name', $StorageAccount, '--resource-group', $ResourceGroup,
    '--enable-versioning', 'true', '--enable-delete-retention', 'true', '--delete-retention-days', '30',
    '-o', 'none') | Out-Null

$accountId = Invoke-Az -AzArgs @('storage', 'account', 'show', '--name', $StorageAccount,
    '--resource-group', $ResourceGroup, '--query', 'id', '-o', 'tsv') -DryRunResult '<storage-account-id>'

# --- 3. data-plane role for the caller --------------------------------------------------------------
if ($account.userType -eq 'servicePrincipal') {
    $principalType = 'ServicePrincipal'
    $principalId = Invoke-Az -AzArgs @('ad', 'sp', 'show', '--id', $account.userName, '--query', 'id', '-o', 'tsv') -DryRunResult '<caller-object-id>'
} else {
    $principalType = 'User'
    $principalId = Invoke-Az -AzArgs @('ad', 'signed-in-user', 'show', '--query', 'id', '-o', 'tsv') -DryRunResult '<caller-object-id>'
}
$role = 'Storage Blob Data Contributor'
$assigned = Invoke-Az -AzArgs @('role', 'assignment', 'list', '--assignee', $principalId, '--role', $role,
    '--scope', $accountId, '--query', '[0].id', '-o', 'tsv') -DryRunResult ''
if (-not $assigned) {
    Invoke-Az -AzArgs @('role', 'assignment', 'create', '--assignee-object-id', $principalId,
        '--assignee-principal-type', $principalType, '--role', $role, '--scope', $accountId, '-o', 'none') | Out-Null
}

# --- 4. container (Entra auth; the new role can take a few minutes to apply) -------------------------
$containerArgs = @('storage', 'container', 'create', '--name', $Container,
    '--account-name', $StorageAccount, '--auth-mode', 'login', '-o', 'none')
if ($DryRun) {
    Invoke-Az -AzArgs $containerArgs | Out-Null
} else {
    $created = $false
    for ($attempt = 1; $attempt -le 12 -and -not $created; $attempt++) {
        if ($null -ne (Invoke-Az -AzArgs $containerArgs -AllowFailure)) { $created = $true; break }
        Write-Host "Container not created yet (role assignment propagating), retry $attempt/12 in 15 s..."
        Start-Sleep -Seconds 15
    }
    if (-not $created) { throw "Could not create container $Container; check that $role is assigned on $accountId." }
}

# --- 5. backend flags -------------------------------------------------------------------------------
$flags = @(
    "-backend-config=storage_account_name=$StorageAccount"
    "-backend-config=container_name=$Container"
    "-backend-config=key=$StateKey"
    "-backend-config=use_azuread_auth=true"
    "-backend-config=tenant_id=$($account.tenantId)"
)
Write-Host ''
if ($DryRun) {
    Write-Host 'DRY RUN finished, nothing was created. A real run would end with:' -ForegroundColor Yellow
} else {
    Write-Host 'Terraform state backend is ready. Next (deploy/terraform/README.md):' -ForegroundColor Green
}
Write-Host "  `$env:ARM_SUBSCRIPTION_ID = '$($account.id)'"
Write-Host '  terraform -chdir=deploy/terraform init `'
for ($i = 0; $i -lt $flags.Count; $i++) {
    $tail = if ($i -lt $flags.Count - 1) { ' `' } else { '' }
    Write-Host "    '$($flags[$i])'$tail"
}
