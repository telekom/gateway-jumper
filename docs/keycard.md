# Cases 3A and 3B: delegated Echo through Kong and Jumper

The SPA or BFF makes one GET. Jumper exchanges the route token (T1) for a separate user token
(T2) for an independent resource server. The `keycard` Spring profile replaces the normal proxy,
listener and event routes. Only the gateway receives the OAuth credential.

```text
SPA → Kong → Jumper     GET gateway route, Bearer T1
             Jumper → Keycard   POST /oauth/2/token, exchange T1 for T2
             Jumper → Echo      GET fixed upstream URL, Bearer T2
SPA ← Kong ← Jumper ← Echo      JSON result
```

Jumper and Echo require the signed JWT header `typ: at+jwt` for both access tokens.
They reject a missing type or a generic `JWT`.
Jumper checks the signature and issuer against the configured zone. It requires an unexpired
user token with a nonblank subject and a single exact route audience, including the path.
The signed `keycard_app_id` and `client_id` must match one configured pair, either the SPA
or the optional BFF. Mixed pairs are denied before exchange. `target` must
name the expected Echo resource as a string or an entry in a string list. Required gateway
scopes, if configured, are matched as whole entries in `scope`. The pilot uses no scopes.

Kong handles the SPA origin's preflight and preserves the exact path and bearer header.
The gateway accepts no query or child path. On each authorized GET, Jumper uses
`client_secret_basic` and an RFC 8693 form with T1 as `subject_token` and the fixed
`expectedTarget` as `resource`. Only configured upstream scopes are requested. The
application credential cache is intentionally unused: it does not identify the incoming grant.

The exchange must return a Bearer access token with the RFC 8693 access-token
`issued_token_type`. Jumper verifies T2 using the same zone keys, requires the exact
upstream audience, a matching user subject, the configured gateway `keycard_app_id`
and any upstream scopes. It starts a fresh GET to the configured HTTPS target with T2
only. The separate Echo process independently verifies T2, its audience, user profile,
gateway identity and scopes. It returns no credentials, headers or user IDs.

Echo must return this JSON for a successful request without scopes or a not-before claim:

```json
{"validated":true,"audience":"https://echo.example.invalid/api/v1","requestId":"<gateway-request-id>","tokenSha256":"<lowercase-hex>","checked":["signature","alg","typ","iss","exp","aud","sub_profile","sub","keycard_app_id"]}
```

Echo returns the gateway request ID and SHA-256 of the exact compact T2 string without the Bearer prefix.
Jumper checks both fields and omits the fingerprint from the browser response. Echo reports its own checks.
This correlates the request and token. It does not independently attest to Echo’s implementation.
Add `nbf` when present and `scope` when the route requires upstream scopes. Order does not matter.
The gateway compares the check set and audience with the expected values before returning a report.
`t1` and `t2` contain selected claims, checked field names and required scopes. `echoChecks` records independent checks.
`sameSubject` reports equality without disclosing the user ID. The SPA never receives the upstream bearer.
The gateway drops upstream headers. Responses are
bounded to 64 KiB. There is no redirect following, token fallback or gateway retry.

| Result | Meaning |
| --- | --- |
| 401 | Missing or invalid bearer, or upstream 401. The SPA may refresh T1 and retry once. |
| 403 | Unauthorized caller, target or scope, exchange 400/403, or upstream 403. |
| 502 | Unavailable exchange, invalid T2, unexpected Echo body, redirect or transport failure. |
| 504 | Inbound validation exceeds 10 seconds or exchange and upstream call exceed 15 seconds. |

Other upstream HTTP errors keep their status without the error body. A valid T1 alone
does not guarantee a downstream grant. Verify `keycard_app_id` on the live exchanged
token corresponds to the gateway application before declaring the pilot successful.

## Trace a failed SPA or BFF call

Open **Gateway calls** in the SPA or BFF and copy `X-Keycard-Request-Id` from the response
headers. `X-Keycard-Failure` carries a stage and a fixed reason code on failure. Search the gateway and Echo JSON logs by
`request_id`. Jumper assigns a new ID per GET (including a retry), ignores browser-supplied
IDs, and sends its ID to Echo. The ID is local to these services; use timestamps to compare
with Keycard Activity. Preflight, ingress failures and unmatched routes may never reach the
handler. For those, start with Kong and the ingress logs.

Each matched request produces a result at INFO (success), WARN (4xx or cancellation) or
ERROR (5xx). Check `role`, `stage`, `reason`, `status` and cumulative `elapsed_ms`.
`peer_status` is the HTTP status from a dependency when available, not necessarily the
status returned to the browser. `exception_type` names the exception class when available.
Set `LOGGING_LEVEL_JUMPER_KEYCARD=DEBUG` on the pilot containers for successful stage
transitions. The diagnostic events use fixed reason codes, not exception messages,
stack traces, HTTP bodies, tokens, credentials or user claims.

| Stage | Examples | Check |
| --- | --- | --- |
| `T1` | `missing_bearer`, `jwt_verification_failed`, `audience_mismatch`, `caller_app_mismatch`, `spa_client_mismatch`, `bff_client_mismatch`, `target_mismatch` | Check the signed application and its paired OAuth client ID, issuer, audience and target |
| `EXCHANGE` | `invalid_grant`, `invalid_target`, `invalid_scope`, `exchange_rejected`, `gateway_auth_rejected`, `exchange_rate_limited`, `invalid_issued_token_type` | Inspect the peer status, Keycard Activity, gateway Secret and exchange response contract |
| `T2` | `subject_mismatch`, `gateway_app_mismatch`, `upstream_scope_missing` | Verify the exchanged token represents the original user and expected gateway for Echo |
| `UPSTREAM` | `upstream_http_error`, `upstream_redirect`, `invalid_echo_result` | Compare Echo's log for the same ID and the configured upstream endpoint |

For exchange 400/403 responses, only recognized OAuth error codes are logged. Unknown
codes and unreadable bodies become `exchange_rejected`. Provider descriptions are omitted.
`timeout`, `dns_failed`, `connect_failed` and `tls_failed` identify transport problems at
the reported stage. `jwt_claim_validation_failed` covers the decoder's issuer and time
checks; the decoder can reject a token before the application's individual checks run.

## Configuration

The deployment repository owns the chart. Use its runbook for rollout and rollback.
Expose `X-Keycard-Request-Id` and `X-Keycard-Failure` only on the pilot route. Exchange errors use `EXCHANGE:exchange_failed` in the browser.

Run `./mvnw clean test -Dtest=KeycardGatewayTest` on Java 25. The test uses ephemeral
signing keys, a stub zone and a stub resource server. Publish the image through the
project's image pipeline and use its digest. If needed, set `kongImage` to an approved
mirror digest. `pullSecret` is for registry access only.

Set `VALUES` to a non-secret file like the following. Use the zone's discovery document
for `issuer` and `jwks`. Copy `spaClientId` and `audience` from the SPA's `clientId` and
`gatewayResource`. The SPA's `gatewayUrl` must equal the route URL. Use the SPA application
identifier for `caller` and `poc_contract.routes.api.upstream_resource` for `expectedTarget`.
For Case 3B, also set `jumper.keycard.bff-caller` and `jumper.keycard.bff-client-id`
(`JUMPER_KEYCARD_BFFCALLER` and `JUMPER_KEYCARD_BFFCLIENTID`) to the BFF's Keycard
application identifier and Keycard OAuth client ID. Use neither the Entra client ID nor
the gateway exchange credential. Omit both to allow only the SPA. The BFF calls the
same route server-side and needs no browser CORS change.
Set `gatewayApplication` to the gateway application identifier, not the management ID or
OAuth client ID. Set both scope lists from the applied route. Deploy the resource server separately.

```yaml
spaOrigin: https://spa.example.invalid
issuer: https://zone.example.invalid
jwks: https://zone.example.invalid/openidconnect/jwks
caller: urn:example:spa
spaClientId: example-pkce
bffCaller: urn:example:bff
bffClientId: example-confidential
audience: https://gateway.example.invalid/poc/echo-api/v1
expectedTarget: https://echo.example.invalid/api/v1
gatewayScopes: []
gatewayApplication: urn:example:gateway
upstreamScopes: []
oauthSecret: keycard-jumper
```

The zone's `publish_exchange_credentials` job must provision `oauthSecret` with keys
`client_id` and `client_secret` in the workload namespace. Use the gateway application's
confidential credential. Restart the gateway deployment after rotation. Never put the
credential values in Helm values, the SPA config or the Echo deployment.

Point the private gateway and Echo aliases at their respective internal load balancers
after the targets are healthy. Both hosts need trusted certificates. The pilot ingress
terminates HTTPS at each load balancer and uses HTTP to the pods. Both processes need
issuer JWKS access. Jumper also needs access to the issuer token endpoint and Echo.

Verify the SPA origin receives the CORS headers and a GET without credentials returns 401.
Sign in, consent and select **Call gateway**. Check for the upstream JSON and correlate
the SPA and gateway issuance events in Keycard Activity. A policy evaluation alone is
insufficient. Check that removing the downstream grant stops new exchanges. To roll back,
restore the previous Helm revision or remove the pilot DNS aliases and uninstall the release.
