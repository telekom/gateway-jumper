# Case 3A: inbound Keycard validation

The first milestone is a browser-visible answer to one question: does this SPA's signed
user token authorize this exact GET? Run the `keycard` profile in its own deployment.
It replaces the normal proxy, listener and event routes. Kong handles the SPA origin's
CORS preflight, then sends the original GET and authorization header to Jumper on loopback.
Only Kong is exposed by the Service. The browser can inspect the result in **Gateway calls**.

```text
SPA  →  Kong  →  Jumper  →  Keycard public signing keys (when needed)
SPA  ←  Kong  ←  Jumper     200 {"stage":"inbound","validated":true,"upstreamCalled":false}
```

Jumper checks the signature and issuer against the configured zone. It requires an unexpired
user token with a nonblank subject and a single exact route audience, including the path.
The signed `keycard_app_id` and `client_id` must identify the configured SPA. `target` must
name the expected Echo resource as a string or an entry in a string list. Required gateway
scopes, if configured, are matched as whole entries in `scope`. The pilot uses no scopes.

The response is local. No user token cache, token exchange, OAuth client secret, local
signing key or Echo server is required. Only the public key set is fetched. A 200 proves
inbound acceptance, not upstream access or a fresh policy decision. Missing or invalid
credentials return 401 with a Bearer challenge. A valid user token with a disallowed app,
client, target or scope returns 403. A validation timeout returns 504. Jumper only accepts
the exact path, with no query parameters or child operations.

## Deployment

Run `./mvnw clean test -Dtest=KeycardGatewayTest` on Java 25. The test uses an ephemeral
signing key and a local JWKS endpoint. Publish the modified Jumper image through the
project's image pipeline and use its digest. If needed, set `kongImage` to an approved
mirror digest. `pullSecret` is for registry access only.

Set `VALUES` to a non-secret file like the following. Use the zone's discovery document
for `issuer` and `jwks`. Copy `spaClientId` and `audience` from the SPA's `clientId` and
`gatewayResource`. The SPA's `gatewayUrl` must equal the route URL. Use the SPA application
identifier for `caller` and `poc_contract.routes.api.upstream_resource` for `expectedTarget`.

```yaml
spaOrigin: https://spa.example.invalid
issuer: https://zone.example.invalid
jwks: https://zone.example.invalid/openidconnect/jwks
caller: urn:example:spa
spaClientId: example-pkce
audience: https://gateway.example.invalid/poc/echo-api/v1
expectedTarget: https://echo.example.invalid/api/v1
gatewayScopes: []
```

From a runner with the pilot `KUBECONFIG` and access to the private cluster, set
`JUMPER_IMAGE` to the published repository and digest. Run from the Jumper repository root:

```sh
helm lint deploy/keycard --strict -f "$VALUES" --set-string jumperImage="$JUMPER_IMAGE"
helm upgrade --install keycard-gateway deploy/keycard -n workloads --atomic --wait --timeout 10m \
  -f "$VALUES" --set-string jumperImage="$JUMPER_IMAGE"
kubectl -n workloads get ingress keycard-gateway
```

Point the private gateway alias at the internal ingress after its targets are healthy.
Verify the SPA origin receives the CORS headers, then check a GET without credentials
returns 401. Sign in through the SPA and select **Call gateway**. Look for the inbound
JSON above. No second credential issuance is expected. For rollback, restore the previous
release revision, or remove the new DNS alias and uninstall this pilot release.
