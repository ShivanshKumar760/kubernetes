{{/*
    A file starting with an underscore is never rendered 
    into a kubernetes object.

    It only holds names template ("define") that 
    other files can reuse with "include"
    
*/}}

{{- define "hello-nginx.fullname" -}}
{{- printf "%s-%s" .Release.Name .Chart.Name | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "hello-nginx.selectorLabels" -}}
app.kubernetes.io/name: {{ .Chart.Name }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{- define "hello-nginx.labels" -}}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version }}
{{ include "hello-nginx.selectorLabels" . }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote}}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}