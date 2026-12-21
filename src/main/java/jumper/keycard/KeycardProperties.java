// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import java.net.URI;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** One fixed operation per deployment. Resource URLs never come from request headers. */
@ConfigurationProperties("jumper.keycard")
public record KeycardProperties(
    URI issuer,
    URI jwks,
    URI audience,
    URI expectedTarget,
    String caller,
    String spaClientId,
    String bffCaller,
    String bffClientId,
    Set<String> gatewayScopes,
    Set<String> upstreamScopes,
    String gatewayApplication) {

  public KeycardProperties {
    requireHttps(issuer);
    requireHttps(jwks);
    requireHttps(audience);
    requireHttps(expectedTarget);
    if (!issuer.getRawPath().isEmpty()
        || !issuer.getAuthority().equals(jwks.getAuthority())
        || jwks.getRawPath().isBlank()) {
      throw new IllegalArgumentException(
          "Configure the issuer origin and its own HTTPS JWKS endpoint");
    }
    if (audience.equals(expectedTarget)
        || !audience.getRawPath().matches("/[A-Za-z0-9_-]+(/[A-Za-z0-9_-]+)*")
        || !expectedTarget.getRawPath().matches("/[A-Za-z0-9_-]+(/[A-Za-z0-9_-]+)*")) {
      throw new IllegalArgumentException(
          "Expected distinct gateway and upstream resources with fixed paths");
    }
    if (gatewayApplication == null || gatewayApplication.isBlank()) {
      throw new IllegalArgumentException("Missing gateway application identifier");
    }
    if (caller == null || caller.isBlank() || spaClientId == null || spaClientId.isBlank()) {
      throw new IllegalArgumentException(
          "Both SPA application identifier and OAuth client ID are required");
    }
    if (bffCaller != null || bffClientId != null) {
      if (bffCaller == null
          || bffCaller.isBlank()
          || bffClientId == null
          || bffClientId.isBlank()
          || caller.equals(bffCaller)
          || spaClientId.equals(bffClientId)) {
        throw new IllegalArgumentException(
            "Configure a distinct BFF application and OAuth client ID together");
      }
    }
    gatewayScopes = scopes(gatewayScopes);
    upstreamScopes = scopes(upstreamScopes);
  }

  private static void requireHttps(URI value) {
    if (value == null
        || !"https".equals(value.getScheme())
        || value.getHost() == null
        || value.getUserInfo() != null
        || value.getRawQuery() != null
        || value.getFragment() != null
        || !value.equals(value.normalize())) {
      throw new IllegalArgumentException(
          "Keycard resources and endpoints must be absolute HTTPS URLs");
    }
  }

  private static Set<String> scopes(Set<String> values) {
    if (values == null) return Set.of();
    if (values.stream().anyMatch(v -> !v.matches("[!#-\\[\\]-~]+"))) {
      throw new IllegalArgumentException("Expected individual OAuth scopes");
    }
    return Set.copyOf(values);
  }
}
