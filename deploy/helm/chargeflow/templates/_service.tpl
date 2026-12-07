{{/*
One ChargeFlow service: ConfigMap, Deployment and Service.
Called with (dict "name" <key of .Values.services> "svc" <its values> "root" $).
*/}}

{{- define "chargeflow.labels" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
app.kubernetes.io/part-of: chargeflow
app.kubernetes.io/component: service
app.kubernetes.io/version: {{ .root.Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .root.Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .root.Chart.Name .root.Chart.Version }}
{{- end }}

{{/* Labels of the monitoring resources (ServiceMonitor, PrometheusRule, dashboard); called with $. */}}
{{- define "chargeflow.monitoringLabels" -}}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/part-of: chargeflow
app.kubernetes.io/component: monitoring
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{- with .Values.metrics.serviceMonitor.additionalLabels }}
{{ toYaml . }}
{{- end }}
{{- end }}

{{- define "chargeflow.selector" -}}
app.kubernetes.io/name: {{ .name }}
app.kubernetes.io/instance: {{ .root.Release.Name }}
{{- end }}

{{- define "chargeflow.dbSecretName" -}}
{{- .Values.db.existingSecret | default "chargeflow-db" -}}
{{- end }}

{{/*
Login and Secret key of a database service (dict name/svc/root): its own role chargeflow_<dbRole> and
key db-password-<dbRole> with db.serviceRoles.enabled (ADR 0021), otherwise db.user and db.secretKey.
*/}}
{{- define "chargeflow.dbUser" -}}
{{- if .root.Values.db.serviceRoles.enabled -}}
chargeflow_{{ required (printf "services.%s.dbRole is required when db.serviceRoles.enabled" .name) .svc.dbRole }}
{{- else -}}
{{ .root.Values.db.user }}
{{- end -}}
{{- end }}

{{- define "chargeflow.dbSecretKey" -}}
{{- if .root.Values.db.serviceRoles.enabled -}}
db-password-{{ required (printf "services.%s.dbRole is required when db.serviceRoles.enabled" .name) .svc.dbRole }}
{{- else -}}
{{ .root.Values.db.secretKey }}
{{- end -}}
{{- end }}

{{/*
Image of a service: <global.imageRegistry>/chargeflow-<name>:<global.imageTag> when both are set,
otherwise services.<name>.image. Setting only one of the two fails, so a forgotten registry or tag
file cannot silently fall back to the local kind images.
*/}}
{{- define "chargeflow.image" -}}
{{- $g := .root.Values.global -}}
{{- if or $g.imageRegistry $g.imageTag -}}
{{- $registry := required "global.imageRegistry is required when global.imageTag is set (the ACR login server, e.g. <acr-name>.azurecr.io)" $g.imageRegistry -}}
{{- $tag := required "global.imageTag is required when global.imageRegistry is set (deploy/azure/image-tag.yaml)" $g.imageTag -}}
{{- printf "%s/chargeflow-%s:%s" (trimSuffix "/" $registry) .name (toString $tag) -}}
{{- else -}}
{{- .svc.image -}}
{{- end -}}
{{- end }}

{{/*
Plain environment of a service: global env, then the service's env, then fixed keys. Values go
through `tpl`, so a values file can derive them from other values (values-azure.yaml builds DB_URL
from azure.postgresHost and OCPI_BASE_URL from ingress.host); plain strings are unchanged.
*/}}
{{- define "chargeflow.env" -}}
{{- $env := merge (dict) (.svc.env | default dict) .root.Values.global.env -}}
{{- $_ := set $env "SPRING_PROFILES_ACTIVE" .root.Values.global.springProfiles -}}
{{- $_ := set $env "SERVER_PORT" (toString .svc.port) -}}
{{- $_ := set $env "TRACING_ENABLED" (toString .root.Values.tracing.enabled) -}}
{{- if .root.Values.tracing.enabled }}
{{- $_ := set $env "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT" .root.Values.tracing.endpoint -}}
{{- $_ := set $env "TRACING_SAMPLING" (toString .root.Values.tracing.sampling) -}}
{{- end }}
{{- if .svc.database }}
{{- $_ := set $env "DB_USER" (include "chargeflow.dbUser" .) -}}
{{- end }}
{{- range $k, $v := $env }}
{{ $k }}: {{ tpl ($v | toString) $.root | quote }}
{{- end }}
{{- end }}

{{- define "chargeflow.service" -}}
{{- $name := .name }}
{{- $svc := .svc }}
{{- $root := .root }}
{{- $env := include "chargeflow.env" . | trim }}
{{- $kv := $root.Values.secrets.keyVault }}
{{- /* keyVaultMount: false opts a service out of the Key Vault CSI mount and workload identity (hasKey: `default` would swallow false). */}}
{{- $mountKv := and $kv.enabled (or (not (hasKey $svc "keyVaultMount")) $svc.keyVaultMount) }}
apiVersion: v1
kind: ConfigMap
metadata:
  name: {{ $name }}-config
  labels:
    {{- include "chargeflow.labels" . | nindent 4 }}
data:
  {{- $env | nindent 2 }}
---
apiVersion: apps/v1
kind: Deployment
metadata:
  name: {{ $name }}
  labels:
    {{- include "chargeflow.labels" . | nindent 4 }}
spec:
  replicas: {{ $svc.replicas | default 1 }}
  revisionHistoryLimit: 3
  strategy:
    type: RollingUpdate
    rollingUpdate:
      maxUnavailable: 0   # a replacement must be ready before the old pod goes
      maxSurge: 1
  selector:
    matchLabels:
      {{- include "chargeflow.selector" . | nindent 6 }}
  template:
    metadata:
      labels:
        {{- include "chargeflow.labels" . | nindent 8 }}
        {{- if $mountKv }}
        azure.workload.identity/use: "true"
        {{- end }}
      annotations:
        checksum/config: {{ $env | sha256sum }}
    spec:
      # Without this, the "redis" Service would inject REDIS_PORT=tcp://..., which Spring reads as
      # the Redis port.
      enableServiceLinks: false
      {{- if $mountKv }}
      # Workload identity for the Key Vault CSI volume (ADR 0015): the federated ServiceAccount, with
      # its token mounted. Without Key Vault (or with keyVaultMount: false) the pod gets no token at all.
      serviceAccountName: {{ $kv.serviceAccountName }}
      automountServiceAccountToken: true
      {{- else }}
      automountServiceAccountToken: false
      {{- end }}
      terminationGracePeriodSeconds: {{ $root.Values.global.terminationGracePeriodSeconds }}
      securityContext:
        runAsNonRoot: true
        runAsUser: 10001    # the "chargeflow" user of docker/service.Dockerfile
        runAsGroup: 10001
        fsGroup: 10001
        seccompProfile: { type: RuntimeDefault }
      containers:
        - name: {{ $name }}
          image: {{ include "chargeflow.image" . }}
          imagePullPolicy: {{ $root.Values.global.imagePullPolicy }}
          ports:
            - name: http
              containerPort: {{ $svc.port }}
          envFrom:
            - configMapRef:
                name: {{ $name }}-config
          {{- $demoSeed := and $svc.demoStationSeed $root.Values.simulator.enabled }}
          {{- if or $svc.database $svc.secretEnv $demoSeed }}
          env:
            {{- if $svc.database }}
            - name: DB_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: {{ include "chargeflow.dbSecretName" $root }}
                  key: {{ include "chargeflow.dbSecretKey" . }}
            {{- end }}
            {{- range $svc.secretEnv }}
            - name: {{ .name }}
              valueFrom:
                secretKeyRef:
                  name: {{ .secretName }}
                  key: {{ .key }}
                  optional: {{ .optional | default false }}
            {{- end }}
            {{- if $demoSeed }}
            # Seeds the demo stations' credentials; the in-cluster simulator derives the same passwords.
            - name: DEMO_STATIONS_SEED
              valueFrom:
                secretKeyRef:
                  name: {{ $kv.syncedSecretName }}
                  key: simulator-seed
            {{- end }}
          {{- end }}
          # Generous: a cold JVM on a busy laptop node, or Flyway waiting for Postgres, takes a while.
          # Liveness and readiness only start once this has succeeded. The window (threshold x 5 s) must
          # exceed Flyway's connect retries (60 x 10 s = 600 s), or the pod is killed before Flyway gives up.
          startupProbe:
            httpGet: { path: /actuator/health/liveness, port: http }
            periodSeconds: 5
            timeoutSeconds: 3
            failureThreshold: {{ $root.Values.global.startupFailureThreshold | default 130 }}
          livenessProbe:
            httpGet: { path: /actuator/health/liveness, port: http }
            periodSeconds: 10
            timeoutSeconds: 3
            failureThreshold: 3
          readinessProbe:
            httpGet: { path: /actuator/health/readiness, port: http }
            periodSeconds: 5
            timeoutSeconds: 3
            failureThreshold: 3
          {{- if $svc.preStopSleepSeconds }}
          lifecycle:
            preStop:
              exec:
                command: ["sleep", "{{ $svc.preStopSleepSeconds }}"]
          {{- end }}
          resources:
            {{- toYaml $svc.resources | nindent 12 }}
          securityContext:
            allowPrivilegeEscalation: false
            readOnlyRootFilesystem: true
            capabilities:
              drop: [ALL]
          volumeMounts:
            - name: tmp
              mountPath: /tmp   # Tomcat work dirs and the JVM's hsperfdata
            {{- if $mountKv }}
            - name: secrets-store
              mountPath: /mnt/secrets-store   # unused by the app; the mount drives the Secret sync
              readOnly: true
            {{- end }}
      volumes:
        - name: tmp
          emptyDir:
            sizeLimit: 256Mi
        {{- if $mountKv }}
        - name: secrets-store
          csi:
            driver: secrets-store.csi.k8s.io
            readOnly: true
            volumeAttributes:
              secretProviderClass: {{ $kv.syncedSecretName }}
        {{- end }}
---
apiVersion: v1
kind: Service
metadata:
  name: {{ $name }}
  labels:
    {{- include "chargeflow.labels" . | nindent 4 }}
spec:
  type: {{ if $svc.nodePort }}NodePort{{ else }}ClusterIP{{ end }}
  selector:
    {{- include "chargeflow.selector" . | nindent 4 }}
  ports:
    - name: http
      port: {{ $svc.port }}
      targetPort: http
      {{- if $svc.nodePort }}
      nodePort: {{ $svc.nodePort }}
      {{- end }}
{{- end }}
