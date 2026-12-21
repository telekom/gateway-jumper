{{- /*
SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
SPDX-License-Identifier: Apache-2.0
*/ -}}
{{- define "keycard.commonEnv" -}}
- {name: SPRING_PROFILES_ACTIVE, value: "zipkin,keycard"}
- {name: MANAGEMENT_TRACING_EXPORT_ZIPKIN_ENABLED, value: "false"}
- {name: JUMPER_MANAGEMENT_PORT, value: "8081"}
- {name: JUMPER_SSL_CERTIFICATEVALIDATIONMODE, value: strict}
- {name: JUMPER_KEYCARD_ISSUER, value: {{ required "issuer required" .Values.issuer | quote }}}
- {name: JUMPER_KEYCARD_JWKS, value: {{ required "jwks required" .Values.jwks | quote }}}
- {name: JUMPER_KEYCARD_AUDIENCE, value: {{ .Values.audience | quote }}}
- {name: JUMPER_KEYCARD_EXPECTEDTARGET, value: {{ .Values.expectedTarget | quote }}}
- {name: JUMPER_KEYCARD_GATEWAYAPPLICATION, value: {{ required "gatewayApplication required" .Values.gatewayApplication | quote }}}
- {name: JUMPER_KEYCARD_UPSTREAMSCOPES, value: {{ join "," .Values.upstreamScopes | quote }}}
{{- end -}}
