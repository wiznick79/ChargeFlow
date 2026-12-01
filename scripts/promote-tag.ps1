<#
.SYNOPSIS
    Writes the promoted image tag into deploy/azure/image-tag.yaml (ADR 0016).

.DESCRIPTION
    Used by the `promote` job in .github/workflows/images.yml with the full commit SHA whose images were
    pushed to ACR. Keeps the leading comment block of the file, replaces the rest with

        global:
          imageTag: <sha>

    and writes UTF-8 without BOM, LF line endings. Running it twice with the same SHA leaves the file
    byte-identical and prints "unchanged". Anything but 40 lowercase hex characters is rejected (exit 1)
    and the file is not touched. Unit-checked by scripts/argocd-check.ps1.

.EXAMPLE
    pwsh scripts/promote-tag.ps1 -Sha $env:GITHUB_SHA
#>
param(
    [Parameter(Mandatory)][AllowEmptyString()][string]$Sha,
    [string]$Path = (Join-Path (Split-Path -Parent $PSScriptRoot) 'deploy/azure/image-tag.yaml')
)
$ErrorActionPreference = 'Stop'

if ($Sha -cnotmatch '^[0-9a-f]{40}$') {
    Write-Error "not a full lowercase commit SHA (40 hex characters): '$Sha'"
    exit 1
}
if (-not (Test-Path $Path -PathType Leaf)) {
    Write-Error "image tag file not found: $Path"
    exit 1
}

$current = [IO.File]::ReadAllText($Path)
$header = @()
foreach ($line in ($current -split "`r?`n")) {
    if ($line -match '^#') { $header += $line } else { break }
}
$content = (($header + 'global:' + "  imageTag: $Sha") -join "`n") + "`n"

if ($content -ceq $current) {
    Write-Host "unchanged: $Path already has imageTag $Sha"
    exit 0
}
[IO.File]::WriteAllText($Path, $content, [Text.UTF8Encoding]::new($false))
Write-Host "updated: $Path imageTag $Sha"
