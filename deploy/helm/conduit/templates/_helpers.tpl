{{- define "conduit.fullname" -}}
{{- if contains "conduit" .Release.Name }}{{ .Release.Name | trunc 40 | trimSuffix "-" }}{{ else }}{{ printf "%s-conduit" .Release.Name | trunc 40 | trimSuffix "-" }}{{ end }}
{{- end }}

{{/* 参数：(list 根 组件名) */}}
{{- define "conduit.name" -}}{{ include "conduit.fullname" (index . 0) }}-{{ index . 1 }}{{- end }}

{{- define "conduit.selector" -}}
app.kubernetes.io/name: conduit
app.kubernetes.io/instance: {{ (index . 0).Release.Name }}
app.kubernetes.io/component: {{ index . 1 }}
{{- end }}

{{- define "conduit.labels" -}}
{{ include "conduit.selector" . }}
app.kubernetes.io/version: {{ (index . 0).Values.image.tag | default (index . 0).Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ (index . 0).Release.Service }}
helm.sh/chart: {{ (index . 0).Chart.Name }}-{{ (index . 0).Chart.Version }}
{{- end }}

{{/* 自己构建的四个镜像 */}}
{{- define "conduit.image" -}}
{{- $v := (index . 0).Values.image -}}
{{ with $v.registry }}{{ trimSuffix "/" . }}/{{ end }}conduit-{{ index . 1 }}:{{ $v.tag | default (index . 0).Chart.AppVersion }}
{{- end }}

{{- define "conduit.secret" -}}
{{ required "必须设置 existingSecret：先执行 deploy/helm/create-secret.sh 建好口令，再加 --set existingSecret=<名字>" .Values.existingSecret }}
{{- end }}

{{/* 从 Secret 取一个环境变量。参数：(list 根 变量名 键 [optional]) */}}
{{- define "conduit.secretEnv" -}}
- name: {{ index . 1 }}
  valueFrom:
    secretKeyRef:
      name: {{ include "conduit.secret" (index . 0) }}
      key: {{ index . 2 }}
      {{- if gt (len .) 3 }}
      optional: true
      {{- end }}
{{- end }}

{{- define "conduit.pgHost" -}}
{{ if .Values.postgresql.enabled }}{{ include "conduit.name" (list . "postgresql") }}{{ else }}{{ required "关掉自带数据库时必须填 postgresql.external.host" .Values.postgresql.external.host }}{{ end }}
{{- end }}
{{- define "conduit.pgPort" -}}{{ if .Values.postgresql.enabled }}5432{{ else }}{{ .Values.postgresql.external.port }}{{ end }}{{- end }}
{{- define "conduit.redisHost" -}}
{{ if .Values.redis.enabled }}{{ include "conduit.name" (list . "redis") }}{{ else }}{{ required "关掉自带 Redis 时必须填 redis.external.host" .Values.redis.external.host }}{{ end }}
{{- end }}
{{- define "conduit.redisPort" -}}{{ if .Values.redis.enabled }}6379{{ else }}{{ .Values.redis.external.port }}{{ end }}{{- end }}
{{- define "conduit.influxUrl" -}}
{{ if .Values.influxdb.enabled }}http://{{ include "conduit.name" (list . "influxdb") }}:8181{{ else }}{{ required "关掉自带时序库时必须填 influxdb.external.url" .Values.influxdb.external.url }}{{ end }}
{{- end }}
{{- define "conduit.emqxHost" -}}
{{ if .Values.emqx.enabled }}{{ include "conduit.name" (list . "emqx") }}{{ else }}{{ required "关掉自带 EMQX 时必须填 emqx.external.host" .Values.emqx.external.host }}{{ end }}
{{- end }}
{{- define "conduit.emqxPort" -}}{{ if .Values.emqx.enabled }}1884{{ else }}{{ .Values.emqx.external.port }}{{ end }}{{- end }}
{{- define "conduit.emqxApi" -}}
{{ if .Values.emqx.enabled }}http://{{ include "conduit.name" (list . "emqx") }}:18083{{ else }}{{ required "关掉自带 EMQX 时必须填 emqx.external.apiUrl" .Values.emqx.external.apiUrl }}{{ end }}
{{- end }}

{{/* 应用 Pod 的公共部分：尽量分散到不同机器、机器失联后尽快移走。参数：(list 根 组件名) */}}
{{- define "conduit.appPod" -}}
{{- $root := index . 0 -}}
# 不注入服务发现变量：名为 emqx 的服务会生成 EMQX_PORT=tcp://… 一类的变量，被 EMQX 与 transport 当成自己的配置
enableServiceLinks: false
automountServiceAccountToken: false
{{- with $root.Values.image.pullSecrets }}
imagePullSecrets: {{ toYaml . | nindent 2 }}
{{- end }}
topologySpreadConstraints:
  - maxSkew: 1
    topologyKey: kubernetes.io/hostname
    whenUnsatisfiable: ScheduleAnyway
    # 只和同一版本的比：不加的话滚动升级时会把还没退出的旧 Pod 算进去，新 Pod 全挤到一台
    matchLabelKeys: [pod-template-hash]
    labelSelector:
      matchLabels: {{- include "conduit.selector" . | nindent 8 }}
tolerations:
  - { key: node.kubernetes.io/not-ready, operator: Exists, effect: NoExecute, tolerationSeconds: {{ $root.Values.failoverSeconds }} }
  - { key: node.kubernetes.io/unreachable, operator: Exists, effect: NoExecute, tolerationSeconds: {{ $root.Values.failoverSeconds }} }
{{- end }}

{{/* 等依赖的端口能连上再启动，免得应用反复退出重启。参数：(dict "root" . "image" 组件 "targets" (list "主机 端口" …)) */}}
{{- define "conduit.waitFor" -}}
- name: wait
  image: {{ include "conduit.image" (list .root .image) }}
  imagePullPolicy: {{ .root.Values.image.pullPolicy }}
  command: ["bash", "-c"]
  args:
    - |
      for t in "$@"; do set -- $t; until (exec 3<>"/dev/tcp/$1/$2") 2>/dev/null; do echo "等待 $1:$2"; sleep 2; done; done
    - wait
    {{- range .targets }}
    - {{ . | quote }}
    {{- end }}
  resources: { requests: { cpu: 10m, memory: 16Mi }, limits: { memory: 64Mi } }
{{- end }}

{{/* 自带数据服务的持久卷。参数：storage */}}
{{- define "conduit.volumeClaim" -}}
- metadata: { name: data }
  spec:
    accessModes: [ReadWriteOnce]
    {{- with .storageClass }}
    storageClassName: {{ . }}
    {{- end }}
    resources: { requests: { storage: {{ .size }} } }
{{- end }}
