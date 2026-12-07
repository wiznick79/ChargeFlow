<#
.SYNOPSIS
    Render assertions for the chargeflow chart: default values vs. the Azure values (ADR 0015).

.DESCRIPTION
    Renders deploy/helm/chargeflow twice and fails unless:
      default values: no Ingress, no SecretProviderClass, no ServiceAccount, no NetworkPolicy, images are the old
                      chargeflow/<module>:dev, AUTH_ENABLED is true for no service;
      Azure values:   (values-azure.yaml + deploy/azure/image-tag.yaml + the placeholders below)
                      all seven Deployments render, station-simulator included; the Ingress objects
                      route exactly /ocpp -> ocpp-gateway, /api -> api-dashboard, /ocpi -> ocpi-service,
                      /admin -> session-service (Prefix) and the dashboard files /, /index.html,
                      /app.js, /style.css -> api-dashboard
                      (Exact only: no `/` Prefix, nothing under /actuator) on the one host, with TLS;
                      images are example.azurecr.io/chargeflow-<module>:bootstrap; every Deployment
                      except station-simulator mounts the Key Vault CSI volume, runs as ServiceAccount
                      chargeflow and has the workload identity label; station-simulator has no CSI volume,
                      no workload identity label and no service account token; the
                      SecretProviderClass chargeflow-backends syncs its eleven keys (the ten plus
                      simulator-seed, which feeds STATION_PASSWORD_SEED of station-simulator and
                      DEMO_STATIONS_SEED of session-service, and no AUTH_* or token key reaches the simulator);
                      no service pod can mount db-password (ADR 0022): only the db-roles Job, as its own
                      ServiceAccount chargeflow-db-admin (its own client id), mounts the SecretProviderClass
                      chargeflow-db-admin (db-admin vault, no secretObjects); every other pod template mounts
                      only classes whose objects lack db-password and runs as another ServiceAccount;
                      api-dashboard alone gets the read-only demo token (AUTH_TOKENS_1_*, key
                      demo-token-sha256) and AUTH_OPEN_PATHS for the dashboard files, no other
                      Deployment references that key;
                      AUTH_ENABLED is true exactly for api-dashboard, session-service and ocpi-service;
                      the five database services cap Hikari at 3 connections (minimum idle 1);
                      no NodePort Service;
                      NetworkPolicies (ADR 0020): a default deny of all ingress that selects every
                      Deployment's pods by label (not the whole namespace), and allow rules only from
                      namespace app-routing-system to exactly the Ingress backends and from
                      station-simulator to ocpp-gateway, each on the service's own TCP port, with no
                      ipBlock, no source-less rule and no egress rules;
      Azure, metrics.serviceMonitor.enabled=true: namespace observability may reach every service on its port;
      Azure, simulator.enabled=false: six Deployments, no station-simulator, no DEMO_STATIONS_SEED,
                      six Secret keys and no simulator-seed, no station-simulator source on ocpp-gateway;
      both:           every container of every Deployment has readOnlyRootFilesystem: true;
      fail-fast:      the Azure values without global.imageRegistry, and ingress.enabled without
                      ingress.host, refuse to render; so do db-password in secrets.keyVault.objects, the
                      services' client id reused for the db-roles Job, and a missing db-admin client id.

    Uses helm and yq from PATH when installed (both are preinstalled on GitHub's ubuntu runners);
    otherwise runs them through Docker (alpine/helm, mikefarah/yq). Needs pwsh 7.
#>
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
Set-Location $root

$helmImage = 'alpine/helm:3.19.0'
$yqImage = 'mikefarah/yq:4.44.3'
$chart = 'deploy/helm/chargeflow'
$azureArgs = @(
    '-f', "$chart/values-azure.yaml", '-f', 'deploy/azure/image-tag.yaml'
    '--set', 'global.imageRegistry=example.azurecr.io'
    # Pinned on purpose: the promote job rewrites deploy/azure/image-tag.yaml with a commit SHA. This
    # check validates chart structure with placeholder environment values, not the promoted tag.
    '--set', 'global.imageTag=bootstrap'
    '--set', 'ingress.host=chargeflow.example.com'
    '--set', 'secrets.keyVault.name=kv'
    '--set', 'secrets.keyVault.tenantId=00000000-0000-0000-0000-000000000000'
    '--set', 'secrets.keyVault.clientId=00000000-0000-0000-0000-000000000000'
    '--set', 'db.serviceRoles.keyVault.name=dbkv'
    '--set', 'db.serviceRoles.keyVault.clientId=22222222-2222-2222-2222-222222222222'
    '--set', 'azure.postgresHost=pg.example.com'
    '--set', 'azure.redisHost=redis.example.com'
    '--set', 'azure.eventHubsNamespace=ns'
)
$modules = 'ocpp-gateway', 'station-simulator', 'session-service', 'billing-service', 'api-dashboard', 'ocpi-service', 'anomaly-service'
$azureModules = $modules   # the Azure values run the in-cluster simulator (simulator.enabled: true)
$azureModulesNoSim = $modules | Where-Object { $_ -ne 'station-simulator' }

$failures = [Collections.Generic.List[string]]::new()
function Check([bool]$Condition, [string]$Message) {
    if ($Condition) { Write-Host "  ok   $Message" } else { Write-Host "  FAIL $Message"; $failures.Add($Message) }
}

# Returns @{ Ok; Out } with stdout and stderr of `helm template`; never throws on a render error.
function Invoke-HelmTemplate([string[]]$HelmArgs) {
    $all = @('template', 'chargeflow', $chart) + $HelmArgs
    $ErrorActionPreference = 'Continue'
    if (Get-Command helm -ErrorAction SilentlyContinue) {
        $out = & helm @all 2>&1
    } else {
        $out = & docker run --rm -v "${root}:/w:ro" -w /w $helmImage @all 2>&1
    }
    $result = @{ Ok = ($LASTEXITCODE -eq 0); Out = ($out | ForEach-Object { "$_" }) -join "`n" }
    # An intentionally failing native call must not leave a non-zero exit code behind (GitHub's pwsh wrapper exits with it).
    $global:LASTEXITCODE = 0
    $result
}

# Multi-document YAML -> array of objects (yq turns it into one JSON array).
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

function Get-Kind($Docs, [string]$Kind) { @($Docs | Where-Object { $_.kind -eq $Kind }) }
function Get-Env($Docs, [string]$Service) {
    $cm = $Docs | Where-Object { $_.kind -eq 'ConfigMap' -and $_.metadata.name -eq "$Service-config" }
    if ($cm) { $cm.data } else { $null }
}
function Test-ReadOnlyRoot($Deployments) {
    foreach ($d in $Deployments) {
        foreach ($c in $d.spec.template.spec.containers) {
            Check ($c.securityContext.readOnlyRootFilesystem -eq $true) "$($d.metadata.name)/$($c.name) has readOnlyRootFilesystem: true"
        }
    }
}

# ---- default values ---------------------------------------------------------------------------
Write-Host 'default values'
$render = Invoke-HelmTemplate @()
Check $render.Ok 'helm template with default values succeeds'
if (-not $render.Ok) { Write-Host $render.Out }
$docs = if ($render.Ok) { ConvertFrom-Manifests $render.Out } else { @() }
$deployments = Get-Kind $docs 'Deployment'
Check ($deployments.Count -eq $modules.Count) "renders $($modules.Count) Deployments (got $($deployments.Count))"
Check ((Get-Kind $docs 'Ingress').Count -eq 0) 'no Ingress'
Check ((Get-Kind $docs 'SecretProviderClass').Count -eq 0) 'no SecretProviderClass'
Check ((Get-Kind $docs 'ServiceAccount').Count -eq 0) 'no ServiceAccount'
Check ((Get-Kind $docs 'NetworkPolicy').Count -eq 0) 'no NetworkPolicy (kindnet does not enforce them)'
Check ((Get-Kind $docs 'Job').Count -eq 0) 'no db-roles Job (every service logs in as db.user on kind)'
foreach ($m in 'session-service', 'billing-service', 'api-dashboard', 'ocpi-service', 'anomaly-service') {
    Check ((Get-Env $docs $m).DB_USER -eq 'chargeflow') "$m DB_USER is chargeflow (got '$((Get-Env $docs $m).DB_USER)')"
}
foreach ($d in $deployments) {
    $image = $d.spec.template.spec.containers[0].image
    Check ($image -eq "chargeflow/$($d.metadata.name):dev") "$($d.metadata.name) image is chargeflow/$($d.metadata.name):dev (got $image)"
    Check ($d.spec.template.spec.automountServiceAccountToken -eq $false) "$($d.metadata.name) does not mount a service account token"
}
foreach ($m in $modules) {
    $env = Get-Env $docs $m
    Check ($null -eq $env -or $env.AUTH_ENABLED -ne 'true') "$m has no AUTH_ENABLED=true"
}
Test-ReadOnlyRoot $deployments

# ---- Azure values -----------------------------------------------------------------------------
Write-Host 'Azure values'
$render = Invoke-HelmTemplate $azureArgs
Check $render.Ok 'helm template with values-azure.yaml succeeds'
if (-not $render.Ok) { Write-Host $render.Out }
$docs = if ($render.Ok) { ConvertFrom-Manifests $render.Out } else { @() }
$deployments = Get-Kind $docs 'Deployment'
$names = @($deployments | ForEach-Object { $_.metadata.name } | Sort-Object)
Check (($names -join ',') -eq (($azureModules | Sort-Object) -join ',')) "Deployments are exactly $($azureModules -join ', ') (got $($names -join ', '))"

$expectedRoutes = @(
    '/ocpp Prefix ocpp-gateway:8080'
    '/api Prefix api-dashboard:8084'
    '/ocpi Prefix ocpi-service:8085'
    '/admin Prefix session-service:8082'
    '/ Exact api-dashboard:8084'
    '/index.html Exact api-dashboard:8084'
    '/app.js Exact api-dashboard:8084'
    '/style.css Exact api-dashboard:8084'
) | Sort-Object
$ingresses = Get-Kind $docs 'Ingress'
Check ($ingresses.Count -ge 1) "renders an Ingress (got $($ingresses.Count))"
$routes = [Collections.Generic.List[string]]::new()
$hosts = [Collections.Generic.HashSet[string]]::new()
foreach ($ing in $ingresses) {
    Check ($null -eq $ing.spec.defaultBackend) "Ingress $($ing.metadata.name) has no defaultBackend"
    Check ($ing.spec.ingressClassName -eq 'webapprouting.kubernetes.azure.com') "Ingress $($ing.metadata.name) uses class webapprouting.kubernetes.azure.com"
    Check (@($ing.spec.tls | Where-Object { $_.secretName -eq 'chargeflow-tls' -and $_.hosts -contains 'chargeflow.example.com' }).Count -eq 1) "Ingress $($ing.metadata.name) has TLS chargeflow-tls for chargeflow.example.com"
    foreach ($rule in $ing.spec.rules) {
        [void]$hosts.Add("$($rule.host)")
        foreach ($p in $rule.http.paths) {
            $routes.Add("$($p.path) $($p.pathType) $($p.backend.service.name):$($p.backend.service.port.number)")
        }
    }
}
$actual = @($routes | Sort-Object)
Check (($actual -join '; ') -eq ($expectedRoutes -join '; ')) "Ingress routes are exactly: $($expectedRoutes -join '; ') (got $($actual -join '; '))"
Check (@($hosts) -join ',' -eq 'chargeflow.example.com') "every Ingress rule is for host chargeflow.example.com (got $(@($hosts) -join ','))"
Check (@($routes | Where-Object { $_ -match '^/actuator' -or $_ -match '^/ Prefix' }).Count -eq 0) 'no /actuator path and no catch-all / Prefix (only / Exact)'
$backends = @($routes | ForEach-Object { ($_ -split ' ')[2] -replace ':.*' } | Sort-Object -Unique)
Check (($backends -join ',') -eq 'api-dashboard,ocpi-service,ocpp-gateway,session-service') "Ingress backends are exactly the four services (got $($backends -join ','))"
$ocpp = $ingresses | Where-Object { $_.spec.rules.http.paths.path -contains '/ocpp' }
Check ($ocpp.metadata.annotations.'nginx.ingress.kubernetes.io/proxy-read-timeout' -eq '3600' -and
       $ocpp.metadata.annotations.'nginx.ingress.kubernetes.io/proxy-send-timeout' -eq '3600') '/ocpp Ingress has 3600 s proxy read/send timeouts'
$issued = @($ingresses | Where-Object { $_.metadata.annotations.'cert-manager.io/cluster-issuer' -eq 'letsencrypt' })
Check ($issued.Count -eq 1) "exactly one Ingress asks cert-manager for the certificate (got $($issued.Count))"

foreach ($d in $deployments) {
    $n = $d.metadata.name
    $spec = $d.spec.template.spec
    $image = $spec.containers[0].image
    Check ($image -eq "example.azurecr.io/chargeflow-${n}:bootstrap") "$n image is example.azurecr.io/chargeflow-${n}:bootstrap (got $image)"
    if ($n -eq 'station-simulator') {
        # The simulator holds no vault access (ADR 0019): no CSI volume or mount, no workload identity, no
        # service account token. Its one secret (simulator-seed) arrives through a secretKeyRef.
        $simCsi = @($spec.volumes | Where-Object { $null -ne $_.csi })
        Check ($simCsi.Count -eq 0) "$n has no CSI volume"
        Check (@($spec.containers | ForEach-Object { $_.volumeMounts } | Where-Object { $_.mountPath -like '*secrets-store*' }).Count -eq 0) "$n mounts no secrets store"
        Check ($null -eq $d.spec.template.metadata.labels.'azure.workload.identity/use') "$n has no azure.workload.identity/use label"
        Check ($spec.serviceAccountName -ne 'chargeflow') "$n does not run as the workload identity ServiceAccount (got '$($spec.serviceAccountName)')"
        Check ($spec.automountServiceAccountToken -eq $false) "$n has automountServiceAccountToken: false"
        continue
    }
    $csi = @($spec.volumes | Where-Object { $_.csi.driver -eq 'secrets-store.csi.k8s.io' -and $_.csi.readOnly -eq $true -and $_.csi.volumeAttributes.secretProviderClass -eq 'chargeflow-backends' })
    Check ($csi.Count -eq 1) "$n has the read-only Key Vault CSI volume"
    $mount = @($spec.containers[0].volumeMounts | Where-Object { $csi.Count -eq 1 -and $_.name -eq $csi[0].name -and $_.readOnly -eq $true })
    Check ($mount.Count -eq 1) "$n mounts the CSI volume read-only"
    Check ($spec.serviceAccountName -eq 'chargeflow') "$n runs as ServiceAccount chargeflow"
    Check ($d.spec.template.metadata.labels.'azure.workload.identity/use' -eq 'true') "$n has pod label azure.workload.identity/use=true"
}
Test-ReadOnlyRoot $deployments

foreach ($m in $azureModules) {
    $env = Get-Env $docs $m
    $want = $m -in 'api-dashboard', 'session-service', 'ocpi-service'
    Check (($env.AUTH_ENABLED -eq 'true') -eq $want) "$m AUTH_ENABLED is $(if ($want) { 'true' } else { 'not true' }) (got '$($env.AUTH_ENABLED)')"
}
# Postgres B_Standard_B1ms has 35 user connections: every database service caps its Hikari pool
# (values-azure.yaml x-db-pool, ADR 0015); the gateway has no datasource.
$dbModules = 'session-service', 'billing-service', 'api-dashboard', 'ocpi-service', 'anomaly-service'
foreach ($m in $azureModules) {
    $env = Get-Env $docs $m
    if ($m -in $dbModules) {
        Check ($env.SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE -eq '3' -and $env.SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE -eq '1') "$m caps its Hikari pool at 3, minimum idle 1 (got '$($env.SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE)'/'$($env.SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE)')"
        Check ($env.DB_URL -like 'jdbc:postgresql://pg.example.com:5432/chargeflow?sslmode=verify-full&sslfactory=org.postgresql.ssl.DefaultJavaSSLFactory*') "$m DB_URL points at azure.postgresHost with sslmode=verify-full and the JRE trust store"
    } else {
        Check ($null -eq $env.SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE) "$m (no database) has no Hikari setting"
    }
}
# session-service's application.yml default is concurrency 6 and pool 16; Azure must keep pinning 3 and 3
# until the pool and postgres_sku_name are reviewed together (docs/performance.md).
$sessionEnv = Get-Env $docs 'session-service'
Check ($sessionEnv.SPRING_KAFKA_LISTENER_CONCURRENCY -eq '3' -and $sessionEnv.SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE -eq '3') "session-service pins listener concurrency 3 and pool 3 on Azure (got '$($sessionEnv.SPRING_KAFKA_LISTENER_CONCURRENCY)'/'$($sessionEnv.SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE)')"
Check ((Get-Env $docs 'ocpi-service').OCPI_BASE_URL -eq 'https://chargeflow.example.com') 'ocpi-service OCPI_BASE_URL is https://chargeflow.example.com'
Check ((Get-Env $docs 'ocpp-gateway').STATION_AUTH_ENABLED -eq 'true') 'ocpp-gateway STATION_AUTH_ENABLED is true'
Check (@(Get-Kind $docs 'Service' | Where-Object { $_.spec.type -eq 'NodePort' }).Count -eq 0) 'no NodePort Service'

# Demo token: read-only, accepted by api-dashboard alone.
$dashEnv = @(($deployments | Where-Object { $_.metadata.name -eq 'api-dashboard' }).spec.template.spec.containers[0].env)
$dashPlain = Get-Env $docs 'api-dashboard'
Check ($dashPlain.AUTH_TOKENS_1_ROLES -eq 'read') "api-dashboard AUTH_TOKENS_1_ROLES is read (got '$($dashPlain.AUTH_TOKENS_1_ROLES)')"
Check ($dashPlain.AUTH_TOKENS_1_NAME -eq 'demo') "api-dashboard AUTH_TOKENS_1_NAME is demo (got '$($dashPlain.AUTH_TOKENS_1_NAME)')"
$demoRef = @($dashEnv | Where-Object { $_.name -eq 'AUTH_TOKENS_1_SHA256' -and $_.valueFrom.secretKeyRef.name -eq 'chargeflow-backends' -and $_.valueFrom.secretKeyRef.key -eq 'demo-token-sha256' })
Check ($demoRef.Count -eq 1) 'api-dashboard AUTH_TOKENS_1_SHA256 comes from Secret chargeflow-backends key demo-token-sha256'
$openPaths = "$($dashPlain.AUTH_OPEN_PATHS)" -split ',' | ForEach-Object { $_.Trim() } | Sort-Object
Check (($openPaths -join ',') -eq (('/actuator/**', '/', '/index.html', '/app.js', '/style.css' | Sort-Object) -join ',')) "api-dashboard AUTH_OPEN_PATHS is exactly the five patterns (got '$($dashPlain.AUTH_OPEN_PATHS)')"
foreach ($d in $deployments | Where-Object { $_.metadata.name -ne 'api-dashboard' }) {
    $leak = @($d.spec.template.spec.containers | ForEach-Object { $_.env } | Where-Object { $_.valueFrom.secretKeyRef.key -eq 'demo-token-sha256' })
    Check ($leak.Count -eq 0) "$($d.metadata.name) has no env referencing demo-token-sha256"
}

# Per-service Postgres roles (ADR 0021): each database service logs in as chargeflow_<role> with the key
# db-password-<role>; only the db-roles Job uses the administrator and db-password.
$roleOf = @{ 'session-service' = 'session'; 'billing-service' = 'billing'; 'api-dashboard' = 'dashboard'; 'ocpi-service' = 'ocpi'; 'anomaly-service' = 'anomaly' }
foreach ($m in $roleOf.Keys) {
    $d = $deployments | Where-Object { $_.metadata.name -eq $m }
    $role = $roleOf[$m]
    Check ((Get-Env $docs $m).DB_USER -eq "chargeflow_$role") "$m DB_USER is chargeflow_$role (got '$((Get-Env $docs $m).DB_USER)')"
    $pw = @($d.spec.template.spec.containers[0].env | Where-Object { $_.name -eq 'DB_PASSWORD' })
    Check ($pw.Count -eq 1 -and $pw[0].valueFrom.secretKeyRef.name -eq 'chargeflow-backends' -and $pw[0].valueFrom.secretKeyRef.key -eq "db-password-$role") "$m DB_PASSWORD comes from chargeflow-backends key db-password-$role"
}
foreach ($d in $deployments) {
    $admin = @($d.spec.template.spec.containers | ForEach-Object { $_.env } | Where-Object { $_.valueFrom.secretKeyRef.key -eq 'db-password' })
    Check ($admin.Count -eq 0) "$($d.metadata.name) has no env referencing the administrator's db-password"
}
$job = @(Get-Kind $docs 'Job' | Where-Object { $_.metadata.name -eq 'db-roles' })
Check ($job.Count -eq 1) 'one db-roles Job'
if ($job.Count -eq 1) {
    $j = $job[0]
    $jc = $j.spec.template.spec.containers[0]
    $jenv = @{}; foreach ($e in $jc.env) { $jenv[$e.name] = $e.value }
    Check ($j.metadata.annotations.'argocd.argoproj.io/hook' -eq 'Sync' -and $j.metadata.annotations.'argocd.argoproj.io/sync-wave' -eq '-1') 'db-roles is an Argo CD Sync hook in wave -1'
    Check ($j.metadata.annotations.'argocd.argoproj.io/hook-delete-policy' -eq 'BeforeHookCreation') 'db-roles is recreated on every sync (BeforeHookCreation)'
    Check ($jc.image -match '^postgres:16-alpine@sha256:[0-9a-f]{64}$') "db-roles runs psql 16 pinned by digest (got '$($jc.image)')"
    Check ($jenv.PGHOST -eq 'pg.example.com' -and $jenv.PGUSER -eq 'chargeflow' -and $jenv.PGDATABASE -eq 'chargeflow') 'db-roles connects to azure.postgresHost as chargeflow to database chargeflow'
    Check ($jenv.PGSSLMODE -eq 'verify-full' -and $jenv.PGSSLROOTCERT -eq 'system') 'db-roles verifies the server certificate (verify-full, system CA bundle)'
    Check (-not ("$($jc.args)" -match 'pw_[a-z]+=')) 'db-roles passes no password on the psql command line'
    Check ($j.spec.template.spec.serviceAccountName -eq 'chargeflow-db-admin' -and $j.spec.template.metadata.labels.'azure.workload.identity/use' -eq 'true') 'db-roles runs as its own workload identity ServiceAccount chargeflow-db-admin'
    $jcsi = @($j.spec.template.spec.volumes | Where-Object { $null -ne $_.csi })
    Check ($jcsi.Count -eq 1 -and $jcsi[0].csi.volumeAttributes.secretProviderClass -eq 'chargeflow-db-admin' -and $jcsi[0].csi.readOnly -eq $true) 'db-roles mounts only the db-admin SecretProviderClass, read-only'
    Check ($jc.securityContext.readOnlyRootFilesystem -eq $true -and $jc.securityContext.allowPrivilegeEscalation -eq $false -and $j.spec.template.spec.securityContext.runAsNonRoot -eq $true) 'db-roles runs non-root with a read-only root filesystem'
}
$sqlCm = @(Get-Kind $docs 'ConfigMap' | Where-Object { $_.metadata.name -eq 'db-roles' })
Check ($sqlCm.Count -eq 1 -and $sqlCm[0].data.'db-roles.sql' -match 'chargeflow_dashboard SET default_transaction_read_only') 'ConfigMap db-roles carries files/db-roles.sql'
$expectedPair = @{ ServiceAccount = 'chargeflow,chargeflow-db-admin'; SecretProviderClass = 'chargeflow-backends,chargeflow-db-admin' }
foreach ($k in 'ServiceAccount', 'SecretProviderClass') {
    $o = @(Get-Kind $docs $k)
    $names = @($o | ForEach-Object { $_.metadata.name } | Sort-Object)
    Check (($names -join ',') -eq $expectedPair[$k]) "$k objects are exactly $($expectedPair[$k]): the services' and the db-roles Job's (got $($names -join ','))"
    Check (@($o | Where-Object { $_.metadata.annotations.'argocd.argoproj.io/sync-wave' -ne '-2' }).Count -eq 0) "every $k is in sync wave -2, before the db-roles Job"
}

$spc = @(Get-Kind $docs 'SecretProviderClass' | Where-Object { $_.metadata.name -eq 'chargeflow-backends' })
Check ($spc.Count -eq 1) 'one SecretProviderClass chargeflow-backends for the services'
$keys = @($spc.spec.secretObjects | Where-Object { $_.secretName -eq 'chargeflow-backends' } | ForEach-Object { $_.data.key } | Sort-Object)
Check (($keys -join ',') -eq 'api-token-sha256,db-password-anomaly,db-password-billing,db-password-dashboard,db-password-ocpi,db-password-session,demo-token-sha256,kafka-jaas,ocpi-token-sha256,redis-key,simulator-seed') "SecretProviderClass syncs chargeflow-backends with the eleven keys, no db-password (got $($keys -join ','))"
Check ($spc.spec.parameters.objects -match 'objectName: demo-token-sha256') 'SecretProviderClass objects list includes demo-token-sha256'
Check ($spc.spec.parameters.objects -match 'objectName: simulator-seed') 'SecretProviderClass objects list includes simulator-seed'

# ADR 0022: no service pod can mount db-password. The administrator's password is only in the db-admin
# vault; its class is mounted by the db-roles Job alone, as the one ServiceAccount federated to the
# db-admin identity, and syncs no Kubernetes Secret.
function Get-SpcObjects($Class) {
    @([regex]::Matches("$($Class.spec.parameters.objects)", '(?m)objectName:\s*(\S+)') | ForEach-Object { $_.Groups[1].Value })
}
$adminSpc = @(Get-Kind $docs 'SecretProviderClass' | Where-Object { $_.metadata.name -eq 'chargeflow-db-admin' })
Check ($adminSpc.Count -eq 1) 'one SecretProviderClass chargeflow-db-admin for the db-roles Job'
if ($adminSpc.Count -eq 1) {
    $a = $adminSpc[0]
    Check ($null -eq $a.spec.secretObjects) 'chargeflow-db-admin syncs no Kubernetes Secret (no secretObjects)'
    Check ($a.spec.parameters.keyvaultName -eq 'dbkv') "chargeflow-db-admin reads the db-admin vault (got '$($a.spec.parameters.keyvaultName)')"
    Check ($a.spec.parameters.clientID -eq '22222222-2222-2222-2222-222222222222') "chargeflow-db-admin reads as the db-admin identity (got '$($a.spec.parameters.clientID)')"
    $adminObjects = @(Get-SpcObjects $a | Sort-Object)
    Check (($adminObjects -join ',') -eq 'db-password,db-password-anomaly,db-password-billing,db-password-dashboard,db-password-ocpi,db-password-session') "chargeflow-db-admin holds db-password and the five role passwords (got $($adminObjects -join ','))"
}
$saClient = @{}
foreach ($o in Get-Kind $docs 'ServiceAccount') { $saClient[$o.metadata.name] = $o.metadata.annotations.'azure.workload.identity/client-id' }
Check ($saClient['chargeflow-db-admin'] -eq '22222222-2222-2222-2222-222222222222') 'ServiceAccount chargeflow-db-admin carries the db-admin client id'
Check ($saClient['chargeflow'] -ne $saClient['chargeflow-db-admin']) 'the services and the db-roles Job have different client ids'
$spcWithAdmin = @(Get-Kind $docs 'SecretProviderClass' | Where-Object { (Get-SpcObjects $_) -contains 'db-password' } | ForEach-Object { $_.metadata.name })
Check (($spcWithAdmin -join ',') -eq 'chargeflow-db-admin') "only chargeflow-db-admin lists db-password (got $($spcWithAdmin -join ','))"
$adminSaClient = $saClient['chargeflow-db-admin']
$workloads = @($docs | Where-Object { $_.kind -in 'Deployment', 'StatefulSet', 'DaemonSet', 'Job', 'CronJob', 'Pod' })
foreach ($w in $workloads) {
    $podSpec = switch ($w.kind) { 'Pod' { $w.spec } 'CronJob' { $w.spec.jobTemplate.spec.template.spec } default { $w.spec.template.spec } }
    $label = "$($w.kind)/$($w.metadata.name)"
    $classes = @($podSpec.volumes | Where-Object { $null -ne $_.csi } | ForEach-Object { $_.csi.volumeAttributes.secretProviderClass })
    $mountsAdmin = @($classes | Where-Object { $spcWithAdmin -contains $_ }).Count -gt 0
    $runsAsAdmin = ($podSpec.serviceAccountName -eq 'chargeflow-db-admin') -or ($podSpec.serviceAccountName -and $saClient[$podSpec.serviceAccountName] -eq $adminSaClient)
    if ($label -eq 'Job/db-roles') {
        Check ($mountsAdmin -and $runsAsAdmin) "$label mounts db-password as the db-admin identity"
    } else {
        Check (-not $mountsAdmin) "$label mounts no SecretProviderClass holding db-password"
        Check (-not $runsAsAdmin) "$label does not run as the db-admin ServiceAccount or identity"
    }
}
foreach ($d in $deployments) {
    $refs = @($d.spec.template.spec.containers | ForEach-Object { $_.env; $_.envFrom } | Where-Object { $_.valueFrom.secretKeyRef.key -eq 'db-password' -or $_.secretRef })
    Check ($refs.Count -eq 0) "$($d.metadata.name) has no secretKeyRef to db-password and no envFrom Secret"
}

# In-cluster simulator: derives the station passwords from the seed; no token of any kind.
$sim = $deployments | Where-Object { $_.metadata.name -eq 'station-simulator' }
Check ($null -ne $sim) 'station-simulator Deployment renders'
if ($sim) {
    $simC = $sim.spec.template.spec.containers[0]
    $simPlain = Get-Env $docs 'station-simulator'
    Check ($sim.spec.replicas -eq 1) "station-simulator has 1 replica (got $($sim.spec.replicas))"
    Check ($simPlain.GATEWAY_URL -eq 'ws://ocpp-gateway:8080/ocpp') "station-simulator GATEWAY_URL is ws://ocpp-gateway:8080/ocpp (got '$($simPlain.GATEWAY_URL)')"
    Check ($simPlain.CHARGEFLOW_SIMULATOR_IDLEBETWEENSESSIONS -eq '120s') "station-simulator CHARGEFLOW_SIMULATOR_IDLEBETWEENSESSIONS is 120s (got '$($simPlain.CHARGEFLOW_SIMULATOR_IDLEBETWEENSESSIONS)')"
    # The dev profile logs every OCPP frame at DEBUG (about 19 MB a day for 3 stations, measured on Azure).
    Check ($simPlain.LOGGING_LEVEL_DEV_CHARGEFLOW -eq 'INFO') "station-simulator LOGGING_LEVEL_DEV_CHARGEFLOW is INFO (got '$($simPlain.LOGGING_LEVEL_DEV_CHARGEFLOW)')"
    $seedRef = @($simC.env | Where-Object { $_.name -eq 'STATION_PASSWORD_SEED' -and $_.valueFrom.secretKeyRef.name -eq 'chargeflow-backends' -and $_.valueFrom.secretKeyRef.key -eq 'simulator-seed' })
    Check ($seedRef.Count -eq 1) 'station-simulator STATION_PASSWORD_SEED comes from Secret chargeflow-backends key simulator-seed'
    Check ($simC.resources.requests.cpu -eq '50m' -and $simC.resources.requests.memory -eq '256Mi') "station-simulator requests 50m/256Mi (got $($simC.resources.requests.cpu)/$($simC.resources.requests.memory))"
    Check ($simC.resources.limits.cpu -eq '500m' -and $simC.resources.limits.memory -eq '384Mi') "station-simulator limits 500m/384Mi (got $($simC.resources.limits.cpu)/$($simC.resources.limits.memory))"
    $simBad = @($simC.env | Where-Object { $_.name -like 'AUTH_*' -or $_.valueFrom.secretKeyRef.key -in 'api-token-sha256', 'demo-token-sha256', 'ocpi-token-sha256' })
    Check ($simBad.Count -eq 0) 'station-simulator has no AUTH_* env and no token secret reference'
    # Failure injection: occasional disconnects, faults and duplicate messages (values-azure.yaml).
    Check ($simPlain.CHARGEFLOW_SIMULATOR_FAILURE_DISCONNECTPROBABILITY -eq '0.005') "station-simulator disconnect probability is 0.005 (got '$($simPlain.CHARGEFLOW_SIMULATOR_FAILURE_DISCONNECTPROBABILITY)')"
    Check ($simPlain.CHARGEFLOW_SIMULATOR_FAILURE_FAULTPROBABILITY -eq '0.005') "station-simulator fault probability is 0.005 (got '$($simPlain.CHARGEFLOW_SIMULATOR_FAILURE_FAULTPROBABILITY)')"
    Check ($simPlain.CHARGEFLOW_SIMULATOR_FAILURE_DUPLICATEPROBABILITY -eq '0.02') "station-simulator duplicate probability is 0.02 (got '$($simPlain.CHARGEFLOW_SIMULATOR_FAILURE_DUPLICATEPROBABILITY)')"
    # The demo stations seeded by session-service are CF-001..CF-003 (chargeflow.demo-stations.count) and
    # the smoke test uses CF-004: the simulator (default 3 stations from CF-001) must stay within the three.
    $simStations = if ($null -eq $simPlain.CHARGEFLOW_SIMULATOR_STATIONS) { 3 } else { [int]$simPlain.CHARGEFLOW_SIMULATOR_STATIONS }
    $simFirst = if ($null -eq $simPlain.CHARGEFLOW_SIMULATOR_FIRSTSTATIONINDEX) { 1 } else { [int]$simPlain.CHARGEFLOW_SIMULATOR_FIRSTSTATIONINDEX }
    Check (($simFirst + $simStations - 1) -le 3) "station-simulator stations stay within CF-001..CF-003 (first $simFirst, count $simStations)"
    Check (@($simPlain.PSObject.Properties | Where-Object { $_.Name -like 'AUTH_*' }).Count -eq 0) 'station-simulator ConfigMap has no AUTH_* key'
}
$seedHolders = @($deployments | Where-Object { @($_.spec.template.spec.containers | ForEach-Object { $_.env } | Where-Object { $_.name -eq 'DEMO_STATIONS_SEED' }).Count -gt 0 } | ForEach-Object { $_.metadata.name })
Check (($seedHolders -join ',') -eq 'session-service') "DEMO_STATIONS_SEED is set on session-service only (got $($seedHolders -join ','))"
$sessSeed = @((($deployments | Where-Object { $_.metadata.name -eq 'session-service' }).spec.template.spec.containers[0].env) | Where-Object { $_.name -eq 'DEMO_STATIONS_SEED' -and $_.valueFrom.secretKeyRef.name -eq 'chargeflow-backends' -and $_.valueFrom.secretKeyRef.key -eq 'simulator-seed' })
Check ($sessSeed.Count -eq 1) 'session-service DEMO_STATIONS_SEED comes from Secret chargeflow-backends key simulator-seed'
$sa = @(Get-Kind $docs 'ServiceAccount' | Where-Object { $_.metadata.name -eq 'chargeflow' })
Check ($sa.Count -eq 1 -and $sa[0].metadata.annotations.'azure.workload.identity/client-id' -eq '00000000-0000-0000-0000-000000000000') 'ServiceAccount chargeflow carries the workload identity client id'

# NetworkPolicies (ADR 0020): default-deny ingress for every service pod; the ingress controller
# namespace reaches exactly the Ingress backends, station-simulator reaches only ocpp-gateway, each on
# the service's own port; no egress rules.
$policies = Get-Kind $docs 'NetworkPolicy'
$expectedPolicies = @('chargeflow-default-deny-ingress', 'ocpp-gateway-ingress', 'api-dashboard-ingress', 'ocpi-service-ingress', 'session-service-ingress') | Sort-Object
$policyNames = @($policies | ForEach-Object { $_.metadata.name } | Sort-Object)
Check (($policyNames -join ',') -eq ($expectedPolicies -join ',')) "NetworkPolicies are exactly $($expectedPolicies -join ', ') (got $($policyNames -join ', '))"
$deny = $policies | Where-Object { $_.metadata.name -eq 'chargeflow-default-deny-ingress' }
Check ($null -ne $deny -and (@($deny.spec.policyTypes) -join ',') -eq 'Ingress' -and $null -eq $deny.spec.ingress) 'chargeflow-default-deny-ingress denies all ingress (policyTypes Ingress, no rules)'
$denySel = $deny.spec.podSelector.matchLabels
Check ($null -ne $denySel -and $denySel.'app.kubernetes.io/part-of' -eq 'chargeflow' -and $denySel.'app.kubernetes.io/component' -eq 'service' -and $denySel.'app.kubernetes.io/instance' -eq 'chargeflow') 'default deny selects the ChargeFlow service pods by label (not the whole namespace: cert-manager solver pods stay reachable)'
foreach ($d in $deployments) {
    $l = $d.spec.template.metadata.labels
    $match = $denySel -and @($denySel.PSObject.Properties | Where-Object { $l.($_.Name) -ne $_.Value }).Count -eq 0
    Check $match "$($d.metadata.name) pods are selected by the default deny"
}
$svcPorts = @{}
foreach ($m in $azureModules) { $svcPorts[$m] = ((Get-Kind $docs 'Service') | Where-Object { $_.metadata.name -eq $m }).spec.ports[0].port }
$fromController = [Collections.Generic.List[string]]::new()
$fromSimulator = [Collections.Generic.List[string]]::new()
foreach ($p in $policies) {
    Check ((@($p.spec.policyTypes) -join ',') -eq 'Ingress' -and $null -eq $p.spec.egress) "NetworkPolicy $($p.metadata.name) restricts ingress only (no egress rules)"
    if ($p.metadata.name -eq 'chargeflow-default-deny-ingress') { continue }
    $target = $p.spec.podSelector.matchLabels.'app.kubernetes.io/name'
    Check ("$($p.metadata.name)" -eq "$target-ingress") "NetworkPolicy $($p.metadata.name) selects the pods of $target"
    foreach ($rule in @($p.spec.ingress)) {
        $ports = @($rule.ports | ForEach-Object { "$($_.protocol)/$($_.port)" })
        Check (($ports -join ',') -eq "TCP/$($svcPorts[$target])") "$($p.metadata.name): a rule opens only TCP/$($svcPorts[$target]) (got $($ports -join ','))"
        $from = if ($null -eq $rule.from) { @() } else { @($rule.from) }
        Check ($from.Count -ge 1) "$($p.metadata.name): no rule without a source (would allow every pod)"
        foreach ($f in $from) {
            Check ($null -eq $f.ipBlock) "$($p.metadata.name): no ipBlock source"
            $ns = $f.namespaceSelector.matchLabels.'kubernetes.io/metadata.name'
            if ($ns -eq 'app-routing-system' -and $null -eq $f.podSelector) { $fromController.Add($target) }
            elseif ($null -eq $f.namespaceSelector -and $f.podSelector.matchLabels.'app.kubernetes.io/name' -eq 'station-simulator') { $fromSimulator.Add($target) }
            else { Check $false "$($p.metadata.name): unexpected source $($f | ConvertTo-Json -Compress -Depth 8)" }
        }
    }
}
$ctl = @($fromController | Sort-Object -Unique)
Check (($ctl -join ',') -eq ($backends -join ',')) "the ingress controller namespace app-routing-system reaches exactly the Ingress backends $($backends -join ',') (got $($ctl -join ','))"
Check ((@($fromSimulator | Sort-Object -Unique) -join ',') -eq 'ocpp-gateway') "station-simulator reaches only ocpp-gateway (got $(@($fromSimulator) -join ','))"

# With the ServiceMonitor on, the Prometheus namespace may scrape every service on its port.
Write-Host 'Azure values, metrics.serviceMonitor.enabled=true'
$render = Invoke-HelmTemplate ($azureArgs + @('--set', 'metrics.serviceMonitor.enabled=true', '--set', 'metrics.dashboard=placeholder'))
Check $render.Ok 'helm template with values-azure.yaml and the ServiceMonitor succeeds'
if (-not $render.Ok) { Write-Host $render.Out }
$docsMon = if ($render.Ok) { ConvertFrom-Manifests $render.Out } else { @() }
foreach ($m in $azureModules) {
    $pol = (Get-Kind $docsMon 'NetworkPolicy') | Where-Object { $_.metadata.name -eq "$m-ingress" }
    $scrape = @($pol.spec.ingress | Where-Object { @($_.from | Where-Object { $_.namespaceSelector.matchLabels.'kubernetes.io/metadata.name' -eq 'observability' }).Count -gt 0 -and
                                                   (@($_.ports | ForEach-Object { "$($_.protocol)/$($_.port)" }) -join ',') -eq "TCP/$($svcPorts[$m])" })
    Check ($scrape.Count -eq 1) "Prometheus (namespace observability) may reach $m on TCP/$($svcPorts[$m])"
}

# ---- Azure values, simulator off ----------------------------------------------------------------
Write-Host 'Azure values, simulator.enabled=false'
$render = Invoke-HelmTemplate ($azureArgs + @('--set', 'simulator.enabled=false'))
Check $render.Ok 'helm template with values-azure.yaml and simulator.enabled=false succeeds'
if (-not $render.Ok) { Write-Host $render.Out }
$docsOff = if ($render.Ok) { ConvertFrom-Manifests $render.Out } else { @() }
$depOff = Get-Kind $docsOff 'Deployment'
$namesOff = @($depOff | ForEach-Object { $_.metadata.name } | Sort-Object)
Check ($depOff.Count -eq 6) "renders six Deployments (got $($depOff.Count))"
Check (($namesOff -join ',') -eq (($azureModulesNoSim | Sort-Object) -join ',')) "Deployments are exactly $($azureModulesNoSim -join ', ') (got $($namesOff -join ', '))"
Check ($namesOff -notcontains 'station-simulator') 'no station-simulator Deployment'
$seedOff = @($depOff | ForEach-Object { $_.spec.template.spec.containers } | ForEach-Object { $_.env } | Where-Object { $_.name -eq 'DEMO_STATIONS_SEED' -or $_.valueFrom.secretKeyRef.key -eq 'simulator-seed' })
Check ($seedOff.Count -eq 0) 'no env anywhere references DEMO_STATIONS_SEED or simulator-seed'
$spcOff = @(Get-Kind $docsOff 'SecretProviderClass' | Where-Object { $_.metadata.name -eq 'chargeflow-backends' })
$keysOff = @($spcOff.spec.secretObjects | Where-Object { $_.secretName -eq 'chargeflow-backends' } | ForEach-Object { $_.data.key } | Sort-Object)
Check (($keysOff -join ',') -eq 'api-token-sha256,db-password-anomaly,db-password-billing,db-password-dashboard,db-password-ocpi,db-password-session,demo-token-sha256,kafka-jaas,ocpi-token-sha256,redis-key') "SecretProviderClass syncs the ten keys (got $($keysOff -join ','))"
Check ($spcOff.spec.parameters.objects -notmatch 'simulator-seed') 'SecretProviderClass objects list has no simulator-seed'
$gwOff = (Get-Kind $docsOff 'NetworkPolicy') | Where-Object { $_.metadata.name -eq 'ocpp-gateway-ingress' }
Check ($null -ne $gwOff -and @($gwOff.spec.ingress | ForEach-Object { $_.from } | Where-Object { $null -ne $_.podSelector }).Count -eq 0) 'ocpp-gateway NetworkPolicy has no station-simulator source'

# ---- fail-fast on missing deployment values -----------------------------------------------------
Write-Host 'fail-fast'
$i = [Array]::IndexOf($azureArgs, 'global.imageRegistry=example.azurecr.io')
$noRegistry = @($azureArgs[0..($i - 2)]) + @($azureArgs[($i + 1)..($azureArgs.Count - 1)])
$render = Invoke-HelmTemplate $noRegistry
Check ((-not $render.Ok) -and $render.Out -match 'global.imageRegistry') 'values-azure.yaml without global.imageRegistry fails with a message naming it'
$render = Invoke-HelmTemplate @('--set', 'ingress.enabled=true')
Check ((-not $render.Ok) -and $render.Out -match 'ingress.host') 'ingress.enabled without ingress.host fails with a message naming it'
$render = Invoke-HelmTemplate @('--set', 'db.serviceRoles.enabled=true', '--set', 'db.serviceRoles.host=pg')
Check ((-not $render.Ok) -and $render.Out -match 'secrets.keyVault.enabled') 'db.serviceRoles without the Key Vault mount fails with a message naming secrets.keyVault.enabled'
$render = Invoke-HelmTemplate ($azureArgs + @('--set', 'services.billing-service.dbRole=ledger'))
Check ((-not $render.Ok) -and $render.Out -match 'dbRole values must be') 'a dbRole that files/db-roles.sql does not create fails the render'
$render = Invoke-HelmTemplate ($azureArgs + @('--set', 'secrets.keyVault.objects={db-password,redis-key}'))
Check ((-not $render.Ok) -and $render.Out -match 'must not list db-password') 'db-password in the services'' SecretProviderClass objects fails the render (ADR 0022)'
$render = Invoke-HelmTemplate ($azureArgs + @('--set', 'db.serviceRoles.keyVault.clientId=00000000-0000-0000-0000-000000000000'))
Check ((-not $render.Ok) -and $render.Out -match 'must differ from secrets.keyVault.clientId') 'the services'' client id reused for the db-roles Job fails the render'
$render = Invoke-HelmTemplate ($azureArgs + @('--set', 'db.serviceRoles.keyVault.clientId='))
Check ((-not $render.Ok) -and $render.Out -match 'db.serviceRoles.keyVault.clientId is required') 'a missing db-admin client id fails the render'
$render = Invoke-HelmTemplate ($azureArgs + @('--set', 'db.serviceRoles.keyVault.serviceAccountName=chargeflow'))
Check ((-not $render.Ok) -and $render.Out -match 'serviceAccountName must differ') 'the services'' ServiceAccount reused for the db-roles Job fails the render'

if ($failures.Count -gt 0) {
    Write-Host "`n$($failures.Count) check(s) failed"
    exit 1
}
Write-Host "`nall chart render checks passed"
exit 0
