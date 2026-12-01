<#
.SYNOPSIS
    Policy check for the Terraform data-service modules: no public network access (plan "Review Focus" 5).

.DESCRIPTION
    Scans every .tf file of deploy/terraform/modules/{postgres,redis,eventhubs} and the root-level .tf
    files of deploy/terraform (a data service declared in the root is held to the same rules), and
    fails when:
      - a module directory is missing or has no .tf file;
      - any resource sets public_network_access_enabled to anything but the literal false, or
        public_network_access (Managed Redis) / publicNetworkAccess (azapi bodies) to anything but
        the literal "Disabled";
      - azurerm_postgresql_flexible_server has no delegated_subnet_id (VNet integration), sets it to
        null, or does not set public_network_access_enabled = false explicitly;
      - azurerm_managed_redis does not set public_network_access = "Disabled" explicitly (the provider
        default is "Enabled");
      - azurerm_eventhub_namespace does not set public_network_access_enabled = false explicitly (the
        provider default is true);
      - an azapi_resource does not set publicNetworkAccess = "Disabled" in its body (azapi has no
        typed default to rely on);
      - a public IP or a firewall rule exists: azurerm_public_ip, azurerm_public_ip_prefix,
        azurerm_postgresql_flexible_server_firewall_rule, azurerm_redis_firewall_rule, or an ip_rule
        (block, dynamic "ip_rule" block or attribute) in any resource.
    Comments are stripped before the scan, so a comment mentioning a setting never counts.

    Static text scan, no Terraform or Azure access needed. Needs pwsh 7.

.PARAMETER ModulesRoot
    Directory holding the module folders; defaults to deploy/terraform/modules of this repository.
    Pass another directory to check a copy (for example a deliberately public variant).

.PARAMETER RootDir
    Directory whose top-level .tf files are scanned too; defaults to the parent of ModulesRoot.

.EXAMPLE
    pwsh scripts/terraform-policy-check.ps1
#>
param(
    [string] $ModulesRoot = (Join-Path (Split-Path -Parent $PSScriptRoot) 'deploy/terraform/modules'),
    [string] $RootDir = (Split-Path -Parent $ModulesRoot)
)
$ErrorActionPreference = 'Stop'

$modules = 'postgres', 'redis', 'eventhubs'
$violations = [System.Collections.Generic.List[string]]::new()

# Removes # and // line comments and /* */ block comments outside double-quoted strings.
function Remove-HclComments([string] $text) {
    $sb = [System.Text.StringBuilder]::new()
    $inString = $false; $inBlock = $false; $inLine = $false
    for ($i = 0; $i -lt $text.Length; $i++) {
        $c = $text[$i]
        $next = if ($i + 1 -lt $text.Length) { $text[$i + 1] } else { [char]0 }
        if ($inLine) {
            if ($c -eq "`n") { $inLine = $false; [void]$sb.Append($c) }
            continue
        }
        if ($inBlock) {
            if ($c -eq '*' -and $next -eq '/') { $inBlock = $false; $i++ }
            elseif ($c -eq "`n") { [void]$sb.Append($c) }
            continue
        }
        if ($inString) {
            [void]$sb.Append($c)
            if ($c -eq '\') { if ($i + 1 -lt $text.Length) { [void]$sb.Append($next); $i++ } }
            elseif ($c -eq '"') { $inString = $false }
            continue
        }
        if ($c -eq '"') { $inString = $true; [void]$sb.Append($c); continue }
        if ($c -eq '#') { $inLine = $true; continue }
        if ($c -eq '/' -and $next -eq '/') { $inLine = $true; $i++; continue }
        if ($c -eq '/' -and $next -eq '*') { $inBlock = $true; $i++; continue }
        [void]$sb.Append($c)
    }
    $sb.ToString()
}

# Returns @{ Type; Name; Body } for every top-level `resource "type" "name" { ... }` block.
function Get-ResourceBlocks([string] $text) {
    $blocks = @()
    foreach ($m in [regex]::Matches($text, 'resource\s+"([^"]+)"\s+"([^"]+)"\s*\{')) {
        $depth = 1; $inString = $false
        $start = $m.Index + $m.Length
        $i = $start
        while ($i -lt $text.Length -and $depth -gt 0) {
            $c = $text[$i]
            if ($inString) {
                if ($c -eq '\') { $i++ } elseif ($c -eq '"') { $inString = $false }
            }
            elseif ($c -eq '"') { $inString = $true }
            elseif ($c -eq '{') { $depth++ }
            elseif ($c -eq '}') { $depth-- }
            $i++
        }
        $blocks += @{ Type = $m.Groups[1].Value; Name = $m.Groups[2].Value; Body = $text.Substring($start, $i - $start - 1) }
    }
    $blocks
}

$forbiddenTypes = 'azurerm_public_ip', 'azurerm_public_ip_prefix',
    'azurerm_postgresql_flexible_server_firewall_rule', 'azurerm_redis_firewall_rule'

# Applies every rule to the resource blocks of one .tf file; $label prefixes the messages.
function Test-TfFile([string] $label, [System.IO.FileInfo] $file) {
    $text = Remove-HclComments (Get-Content $file.FullName -Raw)
    foreach ($r in Get-ResourceBlocks $text) {
        $where = "${label}/$($file.Name): $($r.Type).$($r.Name)"
        $body = $r.Body

        if ($forbiddenTypes -contains $r.Type) {
            $violations.Add("${where}: public IP / firewall rule resource is not allowed")
        }
        foreach ($a in [regex]::Matches($body, '(?m)^\s*public_network_access_enabled\s*=\s*(.+?)\s*$')) {
            if ($a.Groups[1].Value -ne 'false') {
                $violations.Add("${where}: public_network_access_enabled = $($a.Groups[1].Value) (must be the literal false)")
            }
        }
        foreach ($a in [regex]::Matches($body, '(?m)^\s*"?(public_network_access|publicNetworkAccess)"?\s*[=:]\s*(.+?)\s*,?\s*$')) {
            if ($a.Groups[2].Value -ne '"Disabled"') {
                $violations.Add("${where}: $($a.Groups[1].Value) = $($a.Groups[2].Value) (must be the literal ""Disabled"")")
            }
        }
        if ($body -match '(?m)^\s*ip_rule\s*\{' -or $body -match '(?m)^\s*ip_rule\s*=' -or
            $body -match '(?m)^\s*dynamic\s+"ip_rule"\s*\{') {
            $violations.Add("${where}: ip_rule opens the public endpoint to addresses")
        }

        $hasPnaFalse = $body -match '(?m)^\s*public_network_access_enabled\s*=\s*false\s*$'
        switch ($r.Type) {
            'azurerm_postgresql_flexible_server' {
                $subnet = [regex]::Match($body, '(?m)^\s*delegated_subnet_id\s*=\s*(.+?)\s*$')
                if (-not $subnet.Success) {
                    $violations.Add("${where}: no delegated_subnet_id (server would get a public endpoint)")
                } elseif ($subnet.Groups[1].Value -eq 'null') {
                    $violations.Add("${where}: delegated_subnet_id = null (server would get a public endpoint)")
                }
                if (-not $hasPnaFalse) {
                    $violations.Add("${where}: public_network_access_enabled = false must be set explicitly")
                }
            }
            'azurerm_managed_redis' {
                if ($body -notmatch '(?m)^\s*public_network_access\s*=\s*"Disabled"\s*$') {
                    $violations.Add("${where}: public_network_access = ""Disabled"" must be set explicitly (default Enabled)")
                }
            }
            'azurerm_eventhub_namespace' {
                if (-not $hasPnaFalse) {
                    $violations.Add("${where}: public_network_access_enabled = false must be set explicitly (default true)")
                }
            }
            'azapi_resource' {
                if ($body -notmatch '(?m)^\s*"?publicNetworkAccess"?\s*[=:]\s*"Disabled"\s*,?\s*$') {
                    $violations.Add("${where}: azapi_resource must set publicNetworkAccess = ""Disabled"" in its body")
                }
            }
        }
    }
}

foreach ($module in $modules) {
    $dir = Join-Path $ModulesRoot $module
    $files = @(if (Test-Path $dir -PathType Container) { Get-ChildItem $dir -Filter *.tf -File })
    if ($files.Count -eq 0) {
        $violations.Add("${module}: module missing (no .tf files in $dir)")
        continue
    }
    foreach ($file in $files) { Test-TfFile $module $file }
}

# Root-level files: a data service (or public IP) declared next to the module calls is checked too.
$rootFiles = @(if (Test-Path $RootDir -PathType Container) { Get-ChildItem $RootDir -Filter *.tf -File })
foreach ($file in $rootFiles) { Test-TfFile 'root' $file }

if ($violations.Count -gt 0) {
    Write-Host "terraform-policy-check: FAIL ($($violations.Count) violation(s))"
    $violations | ForEach-Object { Write-Host "  - $_" }
    exit 1
}
Write-Host "terraform-policy-check: PASS (modules $($modules -join ', ') and $($rootFiles.Count) root .tf files: no public network access, no public IP)"

exit 0
