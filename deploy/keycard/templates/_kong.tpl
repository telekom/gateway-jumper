{{- /*
SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
SPDX-License-Identifier: Apache-2.0
*/ -}}
{{- define "keycard.kong" -}}
_format_version: "3.0"
services:
  - name: keycard-jumper
    url: http://127.0.0.1:8080
    retries: 0
    routes:
      - name: echo-api
        paths: [{{ printf "~%s$" (urlParse .Values.audience).path | quote }}]
        methods: [GET, OPTIONS]
        strip_path: false
        plugins:
          - name: cors
            config:
              origins: [{{ .Values.spaOrigin | quote }}]
              methods: [GET, OPTIONS]
              headers: [Authorization]
              exposed_headers: [X-Keycard-Request-Id, X-Keycard-Failure]
              credentials: false
              preflight_continue: false
{{- end -}}
