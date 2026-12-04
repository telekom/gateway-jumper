<!--
SPDX-FileCopyrightText: 2023 Deutsche Telekom AG

SPDX-License-Identifier: CC0-1.0    
-->

# Jumper

[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSES/Apache-2.0.txt)

## About

Jumper is a cloud-native scalable API Gateway expected to run as a sidecar of Kong API Gateway.
It is based on [Spring Cloud Gateway](https://spring.io/projects/spring-cloud-gateway).

Its purpose is mainly advanced token (OAuth 2.0) handling, enabling support for:

* Mesh functionality
* External authorization
* Gateway token generation
* Header customization
* Service event listening (creates events for issued traffic)

On the incoming side, it is called by Kong. On the outgoing side, it is the last component that calls the provider.
For its functionality, it relies on information provided by the Kong component using headers, while remaining stateless itself.

```mermaid
flowchart LR
    consumer((Consumer))
    iris[Iris]

    subgraph gateway [Gateway]
        direction TB
        kong[Kong]
        jumper[Jumper]
        issuerService[Issuer Service]
    end

    providerIdp[Provider IdP]
    provider((Provider))

    consumer -.->|request token| iris
    iris -.->|token| consumer
    consumer -->|request| kong
    kong --> jumper
    jumper -.->|optional token request| providerIdp
    jumper --> provider
    provider -.->|get public key| issuerService

    classDef gatewayNode fill:#f8d7da,stroke:#c0392b,stroke-width:1px,color:#111;
    classDef external fill:#f7f7f7,stroke:#666,stroke-width:1px,color:#111;
    class kong,jumper,issuerService gatewayNode;
    class consumer,iris,providerIdp,provider external;
```

## Getting Started

The easiest way to get started is to build your own Jumper image using [Jib](#jib-image-builds).

Once you have that, refer to the [Configuration](#configuration) section to find out how to use Jumper locally or deploy it using the [Stargate Helm Chart](https://github.com/telekom/gateway-kong-charts).

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for build and test prerequisites, optional
local Git hooks, and the commit message policy. All contributors must follow the
[Code of Conduct](CODE_OF_CONDUCT.md).

## Releases

> [!NOTE]  
> This section describes the release flow in this repo. It is only relevant if you are a maintainer of the project.

Releases are automatic. Every push to a release branch is validated, and if the commits since the last release warrant one, a version is published without any manual trigger.

### Branch roles

| Branch | Publishes | Example version |
| --- | --- | --- |
| `main` | Stable versions | `4.12.3` |
| `next` | Release candidates, on the `next` channel | `5.0.0-rc.1` |

`main` is the default branch and produces stable releases. `next` is the release-candidate line: it exists whenever a change requires validation in a customer-facing environment before it is promoted to stable. Once that version is promoted into `main`, `next` is deleted, and it is recreated from `main` when a future prerelease line is needed.

Versions follow the default semantic-release rules with the [Conventional Commits](https://www.conventionalcommits.org/) preset. `feat` publishes a minor version; `fix` and `perf` publish a patch. A `!` marker or `BREAKING CHANGE:` footer publishes a major version for any commit type. Recognized reverts publish a patch. Other commits, including non-breaking `docs`, `ci`, and `chore` commits, do not trigger a release.

### Which branch a change goes to

A change that belongs in both lines goes into `main` first and is forward-ported to `next` afterwards. This ensures that stable always receives
all features and fixes and nothing stays only on `next`.

Merge `main` into `next` after a stable release rather than letting the branches drift. This will publish a release candidate containing the fix. Merge rather than rebase: `next` is protected and its release candidates are already published, so its history cannot be rewritten.

### Image tagging strategy

For each released version the pipeline builds an image tagged with that version, scans the image, signs it, then creates the Git tag and GitHub release.

CI ensures that exact version tags such as `4.12.3` and `5.0.0-rc.1` are immutable. The floating `latest` and `next` tags track the newest stable release and the newest release candidate respectively.

Pull requests build a preview image tagged `pr-<number>-<branch>`. It is built and signed the same way a release is.

Preview and release image scans fail CI on HIGH or CRITICAL OS or library vulnerabilities, except findings with statuses `affected`, `under_investigation`, and `not_affected`. `affected` means no vendor fix is recorded yet, so CI starts blocking that finding once Trivy records a fix. `under_investigation` and `not_affected` findings are excluded because they are not currently confirmed as actionable vulnerabilities. The scans still fail on `end_of_life`, `will_not_fix`, and `fix_deferred` findings. Keep the same `TRIVY_IGNORE_STATUS` list on both scans. Do not replace it with `ignore-unfixed: true`, which also suppresses `end_of_life`, `will_not_fix`, and `fix_deferred` findings.

A failed scan blocks signing and release publication. Image tags are pushed before scanning, so a failed scan can leave an unsigned image in the registry.

Pull requests from forks do not build a preview image, because GitHub withholds registry credentials from them. If you need to deploy such a change, merge it to next and deploy the resulting RC image.

### Where each artifact may be deployed

This is a convention, not a hard rule:

| Artifact | Example tag | Signed | Internal environments | Customer-facing environments | Production |
| --- | --- | --- | --- | --- | --- |
| Pull request preview | `pr-42-my-branch` | Yes | Yes | No | No |
| Release candidate | `5.0.0-rc.1` | Yes | Yes | Yes | No |
| Stable release | `4.12.3` | Yes | Yes | Yes | Yes |

A preview image exists so a change can be tried before it is merged. A release candidate is built from code already merged to `next`, so it can carry customer-facing traffic. Only a stable release should go to production.

### Completing an interrupted release

If a release run fails, re-run it. If it failed before the image was pushed, the re-run builds normally. If it failed after the image was pushed, the re-run verifies the existing digest's signature and scan, skips the build, and finishes creating the Git tag and GitHub release.

### Building an image for an existing tag

If a Git tag exists without a usable image, dispatch the **Build** workflow from
`main` with the existing version tag:

```bash
gh workflow run build.yml --repo telekom/gateway-jumper --ref main -f release_tag=4.17.4
```

The workflow accepts stable tags such as `4.17.4` and release candidates such as
`5.0.0-rc.1`. The tag must point to a commit in `main` or `next` history. The
workflow resolves the tag once, tests that commit, then builds, scans, signs, and
verifies its versioned image using the configured registry and signing credentials.
The tagged source must contain the registry-login action used by the build job.

Recovery does not create a GitHub release or update `latest` or `next`. If the
image already exists, recovery checks its revision label against the resolved
commit and reuses its digest. It refuses an image from another or unknown commit.
After the scan passes, recovery signs and verifies that digest, so a retry can
complete a previous run that stopped before signing.

## Licensing

This project follows the [REUSE standard for software licensing](https://reuse.software/).
Each file contains copyright and license information, and license texts can be found in the [./LICENSES](./LICENSES) folder. For more information visit <https://reuse.software/>.

## Building

### Packaging the Application

This project is built with [Maven](https://maven.apache.org/). It is validated to be compatible with version 3.9.x. To build the project, run:

```bash
./mvnw clean package
```

This will build the project and run all tests. The resulting artifacts will be placed in the `target` directory.

### OCI Image Builds

Container images are built using [Jib](https://github.com/GoogleContainerTools/jib), which creates optimized, layered OCI images directly from Maven without requiring a Docker daemon.

#### Build to Local Docker Daemon

```bash
./mvnw jib:dockerBuild
```

This builds the image and loads it into your local Docker daemon as `jumper`.

#### Customizing the Base Image

The base image is pinned by digest in the `jib.base-image` property of `pom.xml`, so every build resolves the same base. A scheduled workflow raises a pull request whenever that tag resolves to a new digest, so do not edit the property by hand.

To build against a different base locally:

```bash
./mvnw jib:dockerBuild -Djib.from.image=<your-preferred-base-image>
```

#### Docker Builds (Deprecated)

The project still contains Dockerfiles, but these are deprecated. Prefer Jib for building container images.

```bash
docker build --platform linux/amd64 -t jumper .
```

Or using the self-contained multi-stage build (no local Maven needed):

```bash
docker build --platform linux/amd64 -t jumper -f Dockerfile.multi-stage .
```

## Configuration

Jumper is typically deployed as part of the Gateway Helm chart, which provides all necessary configuration parameters and sensible defaults.

### Helm Deployment

For production deployments, refer to the jumper section in the Gateway Helm chart's values.yaml file in the [official repository](https://github.com/telekom/gateway-kong-charts).

### Local Configuration

For local development and testing, Jumper uses Spring Boot's configuration mechanism with properties defined in [`application.yml`](src/main/resources/application.yml). The application can be configured through environment variables that are referenced in this configuration file.

The application and Spring management endpoints use the same listener by default. Set
`JUMPER_MANAGEMENT_PORT` to expose management endpoints such as `/actuator/health` on a separate
listener. Kubernetes-compatible `/livez` and `/readyz` probes remain available on the main
application listener whether management endpoints use the same listener or a separate one.

| Environment variable | Purpose | Default |
| --- | --- | --- |
| `JUMPER_PORT` | Main application listener port | `8080` |
| `JUMPER_MANAGEMENT_PORT` | Spring management listener port | Unset; shares the application listener |

For additional standard Spring Boot properties, refer to the [Spring Boot documentation](https://docs.spring.io/spring-boot/appendix/application-properties/index.html).

### OAuth Token Background Refresh

Jumper refreshes cached OAuth tokens in the background while continuing to serve a token that is
still safe to forward. This applies to tokens fetched for mesh routing and external authorization.
The refresh policy can be configured with these environment variables (also documented on
`OauthTokenFetchProperties`):

| Environment variable | Default | Description |
|---|---|---|
| `JUMPER_OAUTH_TOKEN_FETCH_CONNECT_TIMEOUT` | `2s` | Maximum time allowed to establish the token endpoint connection. |
| `JUMPER_OAUTH_TOKEN_FETCH_OVERALL_TIMEOUT` | `10s` | Maximum duration of one shared token fetch, including retries. |
| `JUMPER_OAUTH_TOKEN_FETCH_REQUEST_WAIT_TIMEOUT` | `4s` | Maximum time one request waits for a shared token fetch before it fails with 504; the fetch itself continues for other waiters and the cache. |
| `JUMPER_OAUTH_TOKEN_FETCH_MAX_RETRIES` | `1` | Maximum retries after a retryable connection failure. |
| `JUMPER_OAUTH_TOKEN_FETCH_RETRY_BACKOFF` | `200ms` | Initial retry backoff. |
| `JUMPER_OAUTH_TOKEN_FETCH_MAX_RETRY_BACKOFF` | `1s` | Maximum retry backoff. |
| `JUMPER_OAUTH_TOKEN_FETCH_ERROR_BODY_LOG_LIMIT` | `8KB` | Maximum identity provider error-body bytes retained for debug logging; the complete body is still drained. |
| `JUMPER_OAUTH_TOKEN_FETCH_REFRESH_AHEAD` | `30s` | Start refreshing this long before token expiry. |
| `JUMPER_OAUTH_TOKEN_FETCH_MIN_SERVE` | `10s` | Do not serve a cached token with this much lifetime or less remaining. A freshly fetched token with a positive lifetime at or below this threshold is forwarded to the waiting requests but not cached, so each request fetches anew. An already expired fetched token is rejected. |
| `JUMPER_OAUTH_TOKEN_FETCH_MINIMUM_BACKGROUND_REFRESH_INTERVAL` | `5s` | Minimum interval after a background refresh finishes before the same token key may be refreshed again. |

`refresh-ahead` must exceed `min-serve`, and `request-wait-timeout` must not exceed
`overall-timeout`. The error-body log limit must be between `1B` and `64KB`. The minimum background
refresh interval bounds request volume when a token's complete lifetime is shorter than
`refresh-ahead`; once a token is no longer safe to serve, its foreground replacement ignores this
interval.

The former `spring.cloud.oauth.connect-timeout` property remains a deprecated fallback for the new
connect-timeout setting. The former seconds-valued `jumper.tokencache.ttlOffset` property remains a
deprecated fallback for `min-serve`. If its value is at least `refresh-ahead`, increase
`JUMPER_OAUTH_TOKEN_FETCH_REFRESH_AHEAD` so it remains greater than `min-serve`.

## Usage Scenarios

Jumper supports various token handling and routing scenarios.  
**Note: Scenarios may overlap across different perspectives.**

### Glossary

* **Gateway** - Set of Kong + Jumper + Issuer service
* **Spacegate** - Gateway accessible from/having access to (after firewall clearance) Internet
* **jumper_config** - Base64 encoded structure used to pass various information

### Token Handling Scenarios

The following describes different scenarios for token handling in Jumper.

"Required Headers" refers to headers coming from Kong to Jumper, while "Outgoing Headers" refers to headers that Jumper sends to the upstream service.

#### One Token

For provider-facing Last Mile Security, Jumper creates a Gateway Token from the incoming token and routing headers.
Jumper replaces the incoming `Authorization` value with `Bearer <Gateway Token>`.

**Required Headers:**
* `remote_api_url` - Target URL for request forwarding
* `api_base_path` - Base path of the Kong service in the initial zone. Passed as `requestPath` claim.
* `realm` - Used to set the correct issuer
* `environment` - Passed as `env` claim

**Token Structure (One Token):**

```
{
  "kid": "<matching certificate available on Issuer service>",
  "typ": "JWT",
  "alg": "RS256"
}
```

```
{
  "sub": "<taken from incoming token>",
  "clientId": "<taken from incoming token>",   
  "azp": "stargate",
  "originZone": "<taken from incoming token>",
  "typ": "Bearer",
  "env": "<taken from header>",
  "operation": "<performed operation>",
  "requestPath": "<taken from header>",
  "originStargate": "<taken from incoming token>",
  "iss": "<composed value with issuer address for created token>",
  "exp": <taken from incoming token>,
  "iat": <taken from incoming token>
}
```

**Outgoing Headers:**
* `Authorization` - Contains `Bearer <Gateway Token>`

##### Audience claim

Providers can configure one audience for the provider-facing token through `jumper_config`:

```json
{
  "claims": {
    "default": [
      { "key": "aud", "value": "checkout-api" }
    ]
  }
}
```

The audience can be a literal `value` or use `valueFrom: "ConsumerClientId"`, which resolves to
the incoming token's `clientId`. Exactly one of `value` or `valueFrom` must be set. Invalid `aud`
configuration fails provider-token generation with an HTTP 500 response.

Provider-token audience precedence is:

1. The configured provider audience.
2. Audience values from the incoming token.
3. The `x-pubsub-subscriber-id` fallback for pub/sub calls.

#### Mesh Token

For calls involving multiple Gateway instances, Jumper obtains an OAuth token from the provider
zone's identity provider and sends it as the upstream `Authorization` header. The original incoming
token is forwarded separately in the `consumer-token` header. Mesh tokens are cached and reused
while valid.

```mermaid
flowchart LR
    consumer((Consumer))
    idpA[Identity Provider<br/>Zone A]
    idpB[Identity Provider<br/>Zone B]
    provider((Provider))

    subgraph zoneA [Zone A]
        direction TB
        kongA[Kong]
        jumperA[Jumper]
        issuerA[Issuer Service]
    end

    subgraph zoneB [Zone B]
        direction TB
        kongB[Kong]
        jumperB[Jumper]
        issuerB[Issuer Service]
    end

    consumer -.->|request token| idpA
    idpA -.->|token| consumer
    consumer --> kongA
    kongA --> jumperA
    jumperA -.->|request mesh token| idpB
    idpB -.->|mesh token| jumperA
    jumperA -->|mesh token + consumer-token| kongB
    kongB --> jumperB
    jumperB -->|provider LMS token| provider
    provider -.->|get public key| issuerB

    classDef gatewayNode fill:#f8d7da,stroke:#c0392b,stroke-width:1px,color:#111;
    classDef external fill:#f7f7f7,stroke:#666,stroke-width:1px,color:#111;
    class kongA,jumperA,issuerA,kongB,jumperB,issuerB gatewayNode;
    class consumer,idpA,idpB,provider external;
```

**Required Headers:**
* `remote_api_url` - URL (including service base path) of the other zone's Gateway, to which the request is forwarded
* `issuer` - Issuer of the provider zone's identity provider
* `client_id` - Client ID for the dedicated client in the provider zone
* `client_secret` - Client secret for the dedicated client in the provider zone

**Outgoing Headers:**
* `Authorization` - Token obtained from the provider zone's identity provider
* `consumer-token` - Original incoming token

#### External Authorization Token

Jumper forwards requests with tokens fetched from provider-defined identity providers (Spacegate only).

```mermaid
flowchart LR
    consumer((Consumer))
    idp[Identity Provider]
    extIdp[External Identity Provider]
    provider((Provider))

    subgraph gateway [Gateway]
        direction TB
        kong[Kong]
        jumper[Jumper]
        issuer[Issuer Service]
    end

    consumer -.->|request token| idp
    idp -.->|token| consumer
    consumer --> kong
    kong --> jumper
    jumper -.->|request token| extIdp
    extIdp -.->|token| jumper
    jumper --> provider

    classDef gatewayNode fill:#f8d7da,stroke:#c0392b,stroke-width:1px,color:#111;
    classDef external fill:#f7f7f7,stroke:#666,stroke-width:1px,color:#111;
    class kong,jumper,issuer gatewayNode;
    class consumer,idp,extIdp,provider external;
```

**Required Headers:**
* `remote_api_url` - Target URL
* `token_endpoint` - Endpoint of external identity provider
* `client_id` - Client ID for external identity provider
* `client_secret` - Client Secret for external IdP

If credentials differ per consumer, the following `jumper_config` can be used instead of `client_id` and `client_secret`:

```
{
  "oauth": {
  "<consumer matching the one from incoming token>": {
    "clientId": "<client id to query token from external idp>",
    "clientSecret": "<client secret to query token from external idp>"
    }
  }
}
```

**Resolution semantics:** Authentication configuration is atomic. A consumer entry that carries any
credential field (`clientId`, `clientSecret`, `clientKey`, `username`, `password`, `refreshToken`) is
used as-is; missing credentials are never filled in from the provider `default` entry. The one
supported partial shape is a **scopes-only** consumer entry: it uses the `default` entry's
credentials with only `scopes` replaced. Without a consumer entry, the `default` entry applies
unchanged.

**Validation:** If the resolved configuration contains no usable client authentication, Jumper
rejects the request with `400 Bad Request` and a descriptive message instead of sending a
credential-less token request to the external IdP, which would surface as an opaque `401`.
Configurations without a `grantType` use the legacy header-based flow, which supports
`clientId` + `clientSecret` only — the other mechanisms require a `grantType` to be set, and the
error message says so. Rejections are counted in the `jumper_external_oauth_config_error_total`
metric with tag `reason="missing_client_auth"`. In the legacy flow, a blank `X-Spacegate-Client-Id`,
`X-Spacegate-Client-Secret` or `X-Spacegate-Scope` header counts as absent and falls back to the
configured value instead of overriding it with an empty string.

**Consumer-provided credentials (deprecated):**

> [!WARNING]
> `X-Spacegate-Client-ID`, `X-Spacegate-Client-Secret` and `X-Spacegate-Scope` are deprecated and
> planned for removal. Configure credentials and scopes per consumer in `jumper_config` instead.

In the legacy flow, consumers can send `X-Spacegate-Client-ID`, `X-Spacegate-Client-Secret` and
`X-Spacegate-Scope` to override the configured client ID, client secret and scope. Each header takes
precedence over the consumer `jumper_config` entry, which takes precedence over the provider headers.
Jumper removes the headers before forwarding the request to the provider. To find the consumers that
still send the headers before they are removed, each legacy token request that carries at least one
non-blank header increments the `jumper_external_oauth_spacegate_headers_total` counter, with these
tags:

* `api_base_path` - Base path of the API
* `consumer` - Client ID of the consumer, taken from the incoming token
* `headers` - The headers that were sent, as a comma-separated list of `client_id`, `client_secret`
  and `scope`

Mesh hops and configurations with a `grantType` are not counted, because they do not read the headers.

#### Basic Auth Token

Supports legacy systems requiring Basic Authorization (Spacegate only). Authorization can be defined globally for a provider, or on a per consumer basis.

**Required Headers:**
* `remote_api_url` - Target URL
* `jumper_config` - Contains Basic Auth configuration with the following format:

```
{
  "basicAuth": {
  "default/<consumer name>": {
    "username": "<username>",
    "password": "<password>"
    }
  }
}
```

#### X-Token-Exchange

Allows passing external provider-specific tokens via the `X-Token-Exchange` header (Spacegate only).

When a consumer sets the `X-Token-Exchange` header containing an external provider-specific token, Jumper will use this value as the `Authorization` header in the request forwarded to the provider.

### Additional Features

#### Spectre Event Listening

Spectre allows a third-party listener application to monitor communication between consumer and provider for specific APIs.

**Prerequisites:**
* Configured `jumper.horizon.publishEventUrl` in application properties
* Properly configured `jumper_config` header with listener settings

```json
{
  "routeListener": {
    "<consumer>": {
      "issue": "<API identifier>",
      "serviceOwner": "<service name>"
    }
  }
}
```

Horizon events are created for matching consumer/provider combinations.
The events contain request/response details including headers and payload.
The created event structure is:

```
{
"time" : "<timestamp>",
"id" : "<event id>",
"type" : "<particular listener event type>",
"source" : "<source name>",
"specversion" : "1.0",
"datacontenttype" : "application/json",
"data" : {
  "consumer" : "<consumer, value from incoming token>",
  "provider" : "service name, value from jumper config",
  "issue" : "<API, value from jumper config>",
  "kind" : "REQUEST/RESPONSE",
  "method" : "<method>",
  "header" : {
    <headers of processed request>
  },
  "payload" : <processed request body>
  }
}
```

#### Zone Failover

If enabled, Jumper can route requests to a failover zone when the primary zone fails.

The following diagram shows how Jumper processes requests in case of an active failover:

```mermaid
flowchart TD
    start([Jumper receives request])
    hasRoutingConfig{routing_config present?}
    normal[Use regular jumper_config processing]
    selectConfig[Take next jumper_config<br/>from routing_config]
    secondary{targetZone missing?}
    targetUnavailable{targetZone skipped<br/>or zone is down?}
    useConfig[Use selected jumper_config<br/>for routing]
    useSecondary[Use secondary/provider config]
    hasNext{another jumper_config exists?}
    unavailable[Respond with 503]
    done((done))

    start --> hasRoutingConfig
    hasRoutingConfig -->|no| normal
    hasRoutingConfig -->|yes| selectConfig
    selectConfig --> secondary
    secondary -->|yes| useSecondary
    secondary -->|no| targetUnavailable
    targetUnavailable -->|no| useConfig
    targetUnavailable -->|yes| hasNext
    hasNext -->|yes| selectConfig
    hasNext -->|no| unavailable
    normal --> done
    useSecondary --> done
    useConfig --> done
    unavailable --> done
```

#### Header Enhancement

Jumper enriches the request with additional headers, depending on the situation.

| Header | Purpose |
|--------|--------|
| X-Spacegate-Token | Copy of incoming token when Spacegate is involved |
| X-Forwarded-* | Adapted to avoid reporting Kong + Jumper as separate hops |
| X-Origin-Stargate | Shows which Gateway host was originally called |
| X-Origin-Zone | Shows which Gateway zone was originally called |

Jumper adds `X-Spacegate-Token` on mesh hops from an internet-facing zone. The Jumper in the
provider zone then forwards it to the provider. This is a candidate for deprecation. To find the APIs that still receive the header,
each provider request that carries it increments the `jumper_spacegate_token_forwarded_total`
counter, with these tags:

* `api_base_path` - Base path of the API that receives the header
* `origin_zone` - Zone of the consumer, taken from the incoming token

Mesh hops are not counted. Requests are not counted if the provider removes the header with
[`removeHeaders`](#header-removal).

#### Header Removal

Providers can list request headers that Jumper must not forward to them. Header names are
case-insensitive.

**Required Headers:**
* `jumper_config` - Contains the list of headers to remove with the following format:

```json
{
  "removeHeaders": ["<header name>", "<header name>"]
}
```

Jumper removes the headers after it has added its own headers, so the list can also remove
headers that Jumper sets, such as `X-Spacegate-Token`, `X-Origin-*` and `X-Forwarded-*`. This also
applies to the `Authorization` header of the One Token, Basic Auth and X-Token-Exchange scenarios.
Tokens that Jumper sets later in the filter chain are always sent: the mesh token and tokens from
an external identity provider.

#### And more

* **Tracing**: [B3 Zipkin propagation](https://github.com/openzipkin/b3-propagation) support (requires `spring.zipkin.baseUrl` configuration)
* **Scope Handling**: If a `scopes` claim is present, scopes are passed to upstream in OneToken for fine-grained authorization
* **Horizon Integration**: `x-pubsub-publisher-id` and `x-pubsub-subscriber-id` headers are passed in OneToken

### Route Types

The following describes the different types of routes implemented in Jumper.

Routes are implemented using varying sets of filters. Here is a short overview:

Filters for standard processing:
* `RequestFilter` - Main processing logic
* `RemoveRequestHeaderFilter` - Removes headers used for passing information from Kong to Jumper
* `ResponseFilter` - Minor tracing adjustments

Spectre-specific filters:
* `RequestTransformationFilter` - Transforms request body
* `SpectreRequestFilter` - Creates Spectre request event (if configured for given consumer/provider combination)
* `ResponseTransformationFilter` - Transforms response body
* `SpectreResponseFilter` - Creates Spectre response event (if configured for given consumer/provider combination)
* `SpectreRoutingFilter` - Sets authorization header and adapts routing path to Horizon

To understand the filter chains per route, please refer to the route implementation in [RoutingConfiguration.java](src/main/java/jumper/config/RoutingConfiguration.java).
The diagrams below summarize the current route definitions. Response-side filters are shown on the
return path, even when their Gateway filter wraps the whole exchange internally.

#### Proxy Route (`jumper_route`)

The default route type that processes the majority of traffic. All token handling scenarios are supported.

```mermaid
sequenceDiagram
    participant call
    participant RequestFilter
    participant UpstreamOAuthFilter
    participant RemoveRequestHeaderFilter
    participant PlaintextValidationFilter
    participant ResponseFilter
    participant upstream

    call->>RequestFilter: request
    Note over RequestFilter,PlaintextValidationFilter: request path
    RequestFilter->>UpstreamOAuthFilter: next
    UpstreamOAuthFilter->>RemoveRequestHeaderFilter: next
    RemoveRequestHeaderFilter->>PlaintextValidationFilter: next
    PlaintextValidationFilter->>upstream: request
    Note over upstream,ResponseFilter: response path
    upstream-->>ResponseFilter: response
    ResponseFilter-->>call: response
```

#### Listener Route (`listener_route`)

Supports payload listening via *Spectre* in addition to the basic functionality of the proxy route.

```mermaid
sequenceDiagram
    participant call
    participant RequestFilter
    participant UpstreamOAuthFilter
    participant RemoveRequestHeaderFilter
    participant RequestTransformationFilter
    participant SpectreRequestFilter
    participant ResponseFilter
    participant ResponseTransformationFilter
    participant SpectreResponseFilter
    participant upstream

    call->>RequestFilter: request
    Note over RequestFilter,SpectreRequestFilter: request path
    RequestFilter->>UpstreamOAuthFilter: next
    UpstreamOAuthFilter->>RemoveRequestHeaderFilter: next
    RemoveRequestHeaderFilter->>RequestTransformationFilter: next
    RequestTransformationFilter->>SpectreRequestFilter: next
    SpectreRequestFilter->>upstream: request
    Note over upstream,ResponseFilter: response path
    upstream-->>ResponseTransformationFilter: response
    ResponseTransformationFilter-->>SpectreResponseFilter: cached response body
    SpectreResponseFilter-->>ResponseFilter: response event handled
    ResponseFilter-->>call: response
```

#### Spectre POST Route (`auto_event_route_post`)

Receives event callback from Horizon. Only required for *Spectre*.
The generic event type is modified to a listener specific one and forwarded to Horizon for further processing.

```mermaid
sequenceDiagram
    participant subscriber as Horizon subscriber
    participant ModifyRequestBody
    participant RemoveRequestParameter as removeRequestParameter
    participant SpectreRoutingFilter
    participant producer as Horizon producer

    subscriber->>ModifyRequestBody: callback
    ModifyRequestBody->>RemoveRequestParameter: SpectreBodyRewrite
    RemoveRequestParameter->>SpectreRoutingFilter: next
    SpectreRoutingFilter->>producer: publish event
```

#### Spectre HEAD Route (`auto_event_route_head`)

Because Jumper acts as a Horizon callback consumer, it has to support a HEAD request for possible healthchecks.
Only required for *Spectre*.

```mermaid
sequenceDiagram
    participant subscriber as Horizon subscriber
    participant RemoveRequestParameter as removeRequestParameter
    participant SpectreRoutingFilter
    participant producer as Horizon producer

    subscriber->>RemoveRequestParameter: healthcheck
    RemoveRequestParameter->>SpectreRoutingFilter: next
    SpectreRoutingFilter->>producer: healthcheck
```
