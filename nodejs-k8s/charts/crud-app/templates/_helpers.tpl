{{/* The release name is used as the base name of every object: `helm install crud-app ...` gives Deployment "crud-app". */}}
{{- define "crud.name" -}}
{{- .Release.Name | trunc 53 | trimSuffix "-" -}}
{{- end -}}

{{/* Labels put on everything we create */}}
{{- define "crud.labels" -}}
app.kubernetes.io/name: {{ include "crud.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
{{- end -}}

{{/* Labels that decide which pods a Service / Deployment selects. Must never change after install. */}}
{{- define "crud.selector" -}}
app: {{ include "crud.name" . }}
{{- end -}}
