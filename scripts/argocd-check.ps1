<#
.SYNOPSIS
    Static checks for the Argo CD app-of-apps (deploy/argocd, ADR 0016) and scripts/promote-tag.ps1.

.DESCRIPTION
    Nothing here talks to a cluster. It fails unless:
      root app:       deploy/argocd/root-app.yaml is the Application chargeflow-root (namespace argocd)
                      on this repository's main branch, path deploy/argocd/apps, automated sync with
                      prune and self-heal, and carries no Helm values in git (Terraform adds them);
      apps chart:     rendered with the placeholders below it yields exactly the Applications
                      cert-manager, cluster-issuer and chargeflow with sync waves
                      cert-manager < cluster-issuer < chargeflow; without the environment values it
                      refuses to render; the ACME server defaults to Let's Encrypt staging;
      chargeflow:     source deploy/helm/chargeflow of this repository at main, valueFiles exactly
                      [values-azure.yaml, ../../azure/image-tag.yaml], each resolving to an existing
                      file relative to the chart path (the second to deploy/azure/image-tag.yaml),
                      parameters exactly the ten per-environment values, destination namespace
                      chargeflow with CreateNamespace=true, automated prune + self-heal, no
                      ignoreDifferences; `helm template` of the chart with exactly that chain and those
                      parameters succeeds and uses the registry and the tag of image-tag.yaml;
      cert-manager:   chart cert-manager from charts.jetstack.io at a pinned version, crds.enabled;
      cluster-issuer: the in-repo chart renders ClusterIssuer letsencrypt (HTTP-01, ingress class
                      webapprouting.kubernetes.azure.com) with the staging or production ACME server
                      and the email it was given; no email or an unknown server refuses to render;
      kubeconform:    root app, apps render and issuer render are valid (Argo CD and cert-manager CRD
                      schemas from the datree CRDs catalog);
      literals:       no email address, password, token, private key or Secret in deploy/argocd;
      promote-tag:    scripts/promote-tag.ps1 rewrites a copy of image-tag.yaml to the given SHA,
                      keeps the header comment, is idempotent and rejects anything but 40 lowercase
                      hex characters without touching the file.

    helm and yq come from PATH when installed (preinstalled on GitHub's ubuntu runners), otherwise
    through Docker (alpine/helm, mikefarah/yq); kubeconform always runs through Docker. Needs pwsh 7.
#>
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$helmImage = 'alpine/helm:3.19.0'
$yqImage = 'mikefarah/yq:4.44.3'
$kubeconformImage = 'ghcr.io/yannh/kubeconform:v0.7.0'
$catalog = 'https://raw.githubusercontent.com/datreeio/CRDs-catalog/main/{{.Group}}/{{.ResourceKind}}_{{.ResourceAPIVersion}}.json'

$repoUrl = 'https://github.com/wiznick79/ChargeFlow.git'
$argoDir = 'deploy/argocd'
$appsChart = "$argoDir/apps"
$issuerChart = "$argoDir/charts/cluster-issuer"
$appChartPath = 'deploy/helm/chargeflow'
$imageTagFile = 'deploy/azure/image-tag.yaml'
$stagingUrl = 'https://acme-staging-v02.api.letsencrypt.org/directory'
$productionUrl = 'https://acme-v02.api.letsencrypt.org/directory'

# What Terraform (deploy/terraform/addons) puts into the root app's helm.valuesObject, with
# placeholders: the ten per-environment values plus the ACME email.
$envValues = [ordered]@{
    'environment.imageRegistry'      = 'example.azurecr.io'
    'environment.ingressHost'        = 'chargeflow.example.com'
    'environment.keyVault.name'      = 'kv'
    'environment.keyVault.tenantId'  = '00000000-0000-0000-0000-000000000000'
    'environment.keyVault.clientId'  = '11111111-1111-1111-1111-111111111111'
    'environment.dbAdmin.keyVaultName' = 'dbkv'
    'environment.dbAdmin.clientId'   = '22222222-2222-2222-2222-222222222222'
    'environment.postgresHost'       = 'pg.example.com'
    'environment.redisHost'          = 'redis.example.com'
    'environment.eventHubsNamespace' = 'ns'
}
$acmeEmail = 'acme@example.com'
# Chart parameter names (values-azure.yaml header) -> the placeholder Terraform passes for them.
$expectedParams = [ordered]@{
    'global.imageRegistry'      = $envValues['environment.imageRegistry']
    'ingress.host'              = $envValues['environment.ingressHost']
    'secrets.keyVault.name'     = $envValues['environment.keyVault.name']
    'secrets.keyVault.tenantId' = $envValues['environment.keyVault.tenantId']
    'secrets.keyVault.clientId' = $envValues['environment.keyVault.clientId']
    'db.serviceRoles.keyVault.name'     = $envValues['environment.dbAdmin.keyVaultName']
    'db.serviceRoles.keyVault.clientId' = $envValues['environment.dbAdmin.clientId']
    'azure.postgresHost'        = $envValues['environment.postgresHost']
    'azure.redisHost'           = $envValues['environment.redisHost']
    'azure.eventHubsNamespace'  = $envValues['environment.eventHubsNamespace']
}

$failures = [Collections.Generic.List[string]]::new()
function Check([bool]$Condition, [string]$Message) {
    if ($Condition) { Write-Host "  ok   $Message" } else { Write-Host "  FAIL $Message"; $failures.Add($Message) }
}

function Invoke-Helm([string[]]$HelmArgs) {
    $ErrorActionPreference = 'Continue'
    if (Get-Command helm -ErrorAction SilentlyContinue) {
        $out = & helm @HelmArgs 2>&1
    } else {
        $out = & docker run --rm -v "${root}:/w:ro" -w /w $helmImage @HelmArgs 2>&1
    }
    $result = @{ Ok = ($LASTEXITCODE -eq 0); Out = ($out | ForEach-Object { "$_" }) -join "`n" }
    # An intentionally failing native call must not leave a non-zero exit code behind (GitHub's pwsh wrapper exits with it).
    $global:LASTEXITCODE = 0
    $result
}

function ConvertFrom-Manifests([string]$Yaml) {
    $ErrorActionPreference = 'Continue'
    if (Get-Command yq -ErrorAction SilentlyContinue) {
        $json = $Yaml | yq ea -o=json '[.] | map(select(. != null))' - 2>&1
    } else {
        $json = $Yaml | docker run --rm -i $yqImage ea -o=json '[.] | map(select(. != null))' - 2>&1
    }
    if ($LASTEXITCODE -ne 0) { throw "yq failed: $json" }
    @(($json | ForEach-Object { "$_" }) -join "`n" | ConvertFrom-Json -Depth 64 -NoEnumerate) | ForEach-Object { $_ }
}

function Invoke-Kubeconform([string]$Yaml) {
    $ErrorActionPreference = 'Continue'
    $out = $Yaml | docker run --rm -i $kubeconformImage -strict -summary -kubernetes-version 1.33.0 `
        -schema-location default -schema-location $catalog - 2>&1
    $result = @{ Ok = ($LASTEXITCODE -eq 0); Out = ($out | ForEach-Object { "$_" }) -join "`n" }
    # An intentionally failing native call must not leave a non-zero exit code behind (GitHub's pwsh wrapper exits with it).
    $global:LASTEXITCODE = 0
    $result
}

function Get-SetArgs($Map) { foreach ($k in $Map.Keys) { '--set-string'; "$k=$($Map[$k])" } }
function Get-Wave($App) { [int]"$($App.metadata.annotations.'argocd.argoproj.io/sync-wave')" }

# ---- files ------------------------------------------------------------------------------------
Write-Host 'files'
$required = "$argoDir/root-app.yaml", "$appsChart/Chart.yaml", "$appsChart/values.yaml", "$issuerChart/Chart.yaml", 'scripts/promote-tag.ps1'
foreach ($f in $required) { Check (Test-Path $f -PathType Leaf) "$f exists" }
if ($failures.Count -gt 0) {
    Write-Host "`n$($failures.Count) check(s) failed"
    exit 1
}

# ---- root app ---------------------------------------------------------------------------------
Write-Host 'root app'
$rootYaml = Get-Content -Raw "$argoDir/root-app.yaml"
$rootApp = @(ConvertFrom-Manifests $rootYaml)
Check ($rootApp.Count -eq 1 -and $rootApp[0].kind -eq 'Application') 'root-app.yaml is one Application'
$r = $rootApp[0]
Check ($r.metadata.name -eq 'chargeflow-root' -and $r.metadata.namespace -eq 'argocd') 'root app is argocd/chargeflow-root'
Check ($r.spec.source.repoURL -eq $repoUrl -and $r.spec.source.targetRevision -eq 'main') "root app tracks $repoUrl at main"
Check ($r.spec.source.path -eq $appsChart) "root app source path is $appsChart"
Check ($null -eq $r.spec.source.helm) 'root app carries no Helm values in git (Terraform sets helm.valuesObject)'
Check ($r.spec.syncPolicy.automated.prune -eq $true -and $r.spec.syncPolicy.automated.selfHeal -eq $true) 'root app syncs automatically with prune and self-heal'
Check ($r.spec.destination.server -eq 'https://kubernetes.default.svc' -and $r.spec.destination.namespace -eq 'argocd') 'root app deploys the child Applications into argocd on the local cluster'

# ---- apps chart -------------------------------------------------------------------------------
Write-Host 'apps chart'
$appsArgs = @('template', 'apps', $appsChart) + @(Get-SetArgs $envValues) + @('--set-string', "acme.email=$acmeEmail")
$render = Invoke-Helm $appsArgs
Check $render.Ok 'apps chart renders with the environment values'
if (-not $render.Ok) { Write-Host $render.Out }
$appsYaml = $render.Out
$apps = if ($render.Ok) { @(ConvertFrom-Manifests $appsYaml) } else { @() }
$names = @($apps | ForEach-Object { "$($_.kind)/$($_.metadata.name)" } | Sort-Object)
Check (($names -join ',') -eq 'Application/cert-manager,Application/chargeflow,Application/cluster-issuer') "apps chart renders exactly the three Applications (got $($names -join ','))"
$cm = $apps | Where-Object { $_.metadata.name -eq 'cert-manager' }
$issuer = $apps | Where-Object { $_.metadata.name -eq 'cluster-issuer' }
$cf = $apps | Where-Object { $_.metadata.name -eq 'chargeflow' }
if ($cm -and $issuer -and $cf) {
    Check ((Get-Wave $cm) -lt (Get-Wave $issuer) -and (Get-Wave $issuer) -lt (Get-Wave $cf)) "sync waves cert-manager ($(Get-Wave $cm)) < cluster-issuer ($(Get-Wave $issuer)) < chargeflow ($(Get-Wave $cf))"
    foreach ($a in $apps) {
        Check ($a.metadata.namespace -eq 'argocd') "$($a.metadata.name) lives in namespace argocd"
        Check ($a.spec.syncPolicy.automated.prune -eq $true -and $a.spec.syncPolicy.automated.selfHeal -eq $true) "$($a.metadata.name) syncs automatically with prune and self-heal"
        Check ($a.metadata.finalizers -contains 'resources-finalizer.argocd.argoproj.io') "$($a.metadata.name) deletes its resources when the Application is deleted"
        Check ($null -eq $a.spec.ignoreDifferences) "$($a.metadata.name) has no ignoreDifferences"
    }
}
foreach ($missing in 'environment.imageRegistry', 'environment.postgresHost') {
    $partial = [ordered]@{}; foreach ($k in $envValues.Keys) { if ($k -ne $missing) { $partial[$k] = $envValues[$k] } }
    $res = Invoke-Helm (@('template', 'apps', $appsChart) + @(Get-SetArgs $partial) + @('--set-string', "acme.email=$acmeEmail"))
    Check ((-not $res.Ok) -and $res.Out -match [regex]::Escape($missing)) "apps chart without $missing refuses to render naming it"
}
$res = Invoke-Helm (@('template', 'apps', $appsChart) + @(Get-SetArgs $envValues))
Check ((-not $res.Ok) -and $res.Out -match 'acme.email') 'apps chart without acme.email refuses to render naming it'

# ---- chargeflow Application ---------------------------------------------------------------------
Write-Host 'chargeflow Application'
if ($cf) {
    $src = $cf.spec.source
    Check ($src.repoURL -eq $repoUrl -and $src.targetRevision -eq 'main' -and $src.path -eq $appChartPath) "source is $appChartPath of $repoUrl at main"
    $valueFiles = @($src.helm.valueFiles)
    Check (($valueFiles -join ',') -eq 'values-azure.yaml,../../azure/image-tag.yaml') "valueFiles are exactly [values-azure.yaml, ../../azure/image-tag.yaml] (got [$($valueFiles -join ', ')])"
    $resolved = foreach ($vf in $valueFiles) {
        $full = [IO.Path]::GetFullPath((Join-Path (Join-Path $root $appChartPath) $vf))
        $rel = [IO.Path]::GetRelativePath($root, $full) -replace '\\', '/'
        Check ((Test-Path $full -PathType Leaf) -and -not $rel.StartsWith('..')) "valueFile $vf resolves to existing $rel inside the repository"
        $rel
    }
    Check ($resolved[-1] -eq $imageTagFile) "the last valueFile is $imageTagFile (got $($resolved[-1]))"
    $params = [ordered]@{}
    foreach ($p in @($src.helm.parameters)) { $params[$p.name] = "$($p.value)" }
    $got = @($params.Keys | Sort-Object) -join ','
    Check ($got -eq (@($expectedParams.Keys | Sort-Object) -join ',')) "parameters are exactly the ten per-environment values (got $got)"
    foreach ($k in $expectedParams.Keys) {
        Check ($params[$k] -eq $expectedParams[$k]) "parameter $k = $($expectedParams[$k]) (got '$($params[$k])')"
    }
    Check ($cf.spec.destination.namespace -eq 'chargeflow' -and $cf.spec.destination.server -eq 'https://kubernetes.default.svc') 'destination is namespace chargeflow on the local cluster'
    Check (@($cf.spec.syncPolicy.syncOptions) -contains 'CreateNamespace=true') 'syncOptions contain CreateNamespace=true'

    # The exact chain Argo CD renders: chart path, its valueFiles in order, then the parameters.
    $chain = @('template', 'chargeflow', $appChartPath)
    foreach ($rel in $resolved) { $chain += @('-f', $rel) }
    foreach ($k in $params.Keys) { $chain += @('--set-string', "$k=$($params[$k])") }
    $chartRender = Invoke-Helm $chain
    Check $chartRender.Ok 'helm template of the chart with the Application''s valueFiles and parameters succeeds'
    if (-not $chartRender.Ok) { Write-Host $chartRender.Out }
    if ($chartRender.Ok) {
        $tag = ((Get-Content $imageTagFile | Where-Object { $_ -match '^\s+imageTag:' }) -split ':', 2)[1].Trim()
        $deps = @(ConvertFrom-Manifests $chartRender.Out | Where-Object { $_.kind -eq 'Deployment' })
        Check ($deps.Count -gt 0) "the render has Deployments ($($deps.Count))"
        $bad = @($deps | Where-Object { $_.spec.template.spec.containers[0].image -ne "example.azurecr.io/chargeflow-$($_.metadata.name):$tag" })
        Check ($bad.Count -eq 0) "every image is example.azurecr.io/chargeflow-<module>:$tag (image-tag.yaml)"
    }
}

# ---- cert-manager Application -------------------------------------------------------------------
Write-Host 'cert-manager Application'
if ($cm) {
    Check ($cm.spec.source.repoURL -eq 'https://charts.jetstack.io' -and $cm.spec.source.chart -eq 'cert-manager') 'chart cert-manager from https://charts.jetstack.io'
    Check ($cm.spec.source.targetRevision -match '^v\d+\.\d+\.\d+$') "chart version is pinned (got $($cm.spec.source.targetRevision))"
    Check ($cm.spec.source.helm.valuesObject.crds.enabled -eq $true) 'crds.enabled is true'
    Check ($cm.spec.destination.namespace -eq 'cert-manager' -and @($cm.spec.syncPolicy.syncOptions) -contains 'CreateNamespace=true') 'deploys to namespace cert-manager (created)'
}

# ---- cluster-issuer Application and chart ---------------------------------------------------------
Write-Host 'cluster-issuer'
if ($issuer) {
    Check ($issuer.spec.source.repoURL -eq $repoUrl -and $issuer.spec.source.targetRevision -eq 'main' -and $issuer.spec.source.path -eq $issuerChart) "source is $issuerChart of $repoUrl at main"
    $iv = $issuer.spec.source.helm.valuesObject
    Check ($iv.email -eq $acmeEmail) 'passes the ACME email from the root values'
    Check ($iv.server -eq 'staging') "ACME server defaults to staging (got $($iv.server))"
}
$res = Invoke-Helm (@('template', 'apps', $appsChart) + @(Get-SetArgs $envValues) + @('--set-string', "acme.email=$acmeEmail", '--set-string', 'acme.server=production'))
$prodIssuer = if ($res.Ok) { ConvertFrom-Manifests $res.Out | Where-Object { $_.metadata.name -eq 'cluster-issuer' } } else { $null }
Check ($prodIssuer.spec.source.helm.valuesObject.server -eq 'production') 'acme.server=production reaches the cluster-issuer Application'

$issuerYaml = ''
foreach ($case in @(@{ Server = 'staging'; Url = $stagingUrl }, @{ Server = 'production'; Url = $productionUrl })) {
    $res = Invoke-Helm @('template', 'cluster-issuer', $issuerChart, '--set-string', "email=$acmeEmail", '--set-string', "server=$($case.Server)")
    Check $res.Ok "issuer chart renders with server=$($case.Server)"
    if (-not $res.Ok) { Write-Host $res.Out; continue }
    if ($case.Server -eq 'staging') { $issuerYaml = $res.Out }
    $ci = @(ConvertFrom-Manifests $res.Out)
    Check ($ci.Count -eq 1 -and $ci[0].kind -eq 'ClusterIssuer' -and $ci[0].metadata.name -eq 'letsencrypt') 'renders exactly ClusterIssuer letsencrypt'
    $acme = $ci[0].spec.acme
    Check ($acme.server -eq $case.Url) "server=$($case.Server) uses $($case.Url) (got $($acme.server))"
    Check ($acme.email -eq $acmeEmail) 'ACME email is the given one'
    Check ($acme.privateKeySecretRef.name -eq "letsencrypt-$($case.Server)-account") "account key Secret letsencrypt-$($case.Server)-account"
    $solvers = @($acme.solvers)
    Check ($solvers.Count -eq 1 -and $solvers[0].http01.ingress.ingressClassName -eq 'webapprouting.kubernetes.azure.com') 'one HTTP-01 solver on ingress class webapprouting.kubernetes.azure.com'
}
$res = Invoke-Helm @('template', 'cluster-issuer', $issuerChart)
Check ((-not $res.Ok) -and $res.Out -match 'email') 'issuer chart without email refuses to render naming it'
$res = Invoke-Helm @('template', 'cluster-issuer', $issuerChart, '--set-string', "email=$acmeEmail", '--set-string', 'server=prod')
Check ((-not $res.Ok) -and $res.Out -match 'server') 'issuer chart with an unknown server refuses to render'

# ---- kubeconform --------------------------------------------------------------------------------
Write-Host 'kubeconform'
$kc = Invoke-Kubeconform (($rootYaml, $appsYaml, $issuerYaml) -join "`n---`n")
Write-Host ($kc.Out -split "`n" | Select-Object -Last 1)
Check $kc.Ok 'root app, apps render and issuer render are valid (Argo CD and cert-manager CRD schemas)'
if (-not $kc.Ok) { Write-Host $kc.Out }

# ---- literals -----------------------------------------------------------------------------------
Write-Host 'literals'
$patterns = [ordered]@{
    'email address' = '[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}'
    'password'      = '(?i)passw(or)?d'
    'token value'   = '(?i)\btoken\s*:\s*\S'
    'private key'   = '-----BEGIN [A-Z ]*PRIVATE KEY-----'
    'Secret object' = '(?m)^\s*kind:\s*Secret\s*$'
}
foreach ($f in Get-ChildItem $argoDir -Recurse -File) {
    $text = Get-Content -Raw $f.FullName
    $rel = [IO.Path]::GetRelativePath($root, $f.FullName) -replace '\\', '/'
    foreach ($p in $patterns.Keys) {
        Check ($text -notmatch $patterns[$p]) "$rel has no $p literal"
    }
}

# ---- promote-tag.ps1 ----------------------------------------------------------------------------
Write-Host 'promote-tag.ps1'
$tmp = Join-Path ([IO.Path]::GetTempPath()) "argocd-check-$PID"
New-Item -ItemType Directory -Force $tmp | Out-Null
try {
    $copy = Join-Path $tmp 'image-tag.yaml'
    Copy-Item $imageTagFile $copy
    $header = @(Get-Content $imageTagFile | Where-Object { $_ -match '^#' })
    $sha = 'a' * 8 + '0123456789abcdef0123456789abcdef'
    $out = & pwsh -NoProfile -File scripts/promote-tag.ps1 -Sha $sha -Path $copy 2>&1
    Check ($LASTEXITCODE -eq 0) "promote-tag.ps1 accepts a 40-hex SHA ($out)"
    $lines = @(Get-Content $copy)
    Check ((@($lines | Where-Object { $_ -match '^#' }) -join "`n") -eq ($header -join "`n")) 'keeps the header comment'
    Check ((@($lines | Where-Object { $_ -notmatch '^#' }) -join "`n") -eq "global:`n  imageTag: $sha") "body is exactly 'global: / imageTag: <sha>'"
    $bytes = [IO.File]::ReadAllBytes($copy)
    Check (-not ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB)) 'writes no BOM'
    Check (-not ([Text.Encoding]::UTF8.GetString($bytes).Contains("`r"))) 'writes LF line endings'
    $out = & pwsh -NoProfile -File scripts/promote-tag.ps1 -Sha $sha -Path $copy 2>&1
    Check ($LASTEXITCODE -eq 0 -and [Linq.Enumerable]::SequenceEqual([byte[]]$bytes, [byte[]][IO.File]::ReadAllBytes($copy))) 'a second run with the same SHA leaves the file byte-identical'
    Check ("$out" -match 'unchanged') "a second run reports unchanged ($out)"
    $parsed = ConvertFrom-Manifests (Get-Content -Raw $copy)
    Check ($parsed.global.imageTag -eq $sha) 'the result parses as YAML with global.imageTag = the SHA'
    foreach ($badSha in 'abc', ('a' * 39), ('a' * 41), ('A' * 40), ('g' * 40), ('a' * 39 + ';'), '') {
        $before = [IO.File]::ReadAllBytes($copy)
        $null = & pwsh -NoProfile -File scripts/promote-tag.ps1 -Sha $badSha -Path $copy 2>&1
        $same = [Linq.Enumerable]::SequenceEqual([byte[]]$before, [byte[]][IO.File]::ReadAllBytes($copy))
        Check ($LASTEXITCODE -ne 0 -and $same) "rejects '$badSha' and leaves the file untouched"
        $global:LASTEXITCODE = 0
    }
} finally {
    Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
}

if ($failures.Count -gt 0) {
    Write-Host "`n$($failures.Count) check(s) failed"
    exit 1
}
Write-Host "`nall Argo CD checks passed"
exit 0
