// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.security.oauth2.jwt.Jwt;

/** Only report completed checks and selected fields. Never serialize a Jwt or a subject. */
record ValidationReport(
    String stage,
    boolean validated,
    String audience,
    String subjectProfile,
    Snapshot t1,
    Snapshot t2,
    Set<String> echoChecks,
    boolean sameSubject) {
  record Snapshot(Map<String, Object> claims, Set<String> checked, Set<String> requiredScopes) {}

  static ValidationReport success(
      KeycardProperties config, Jwt route, Jwt upstream, EchoResult echo) {
    return new ValidationReport(
        "upstream",
        true,
        echo.audience(),
        "user",
        snapshot(route, true, config.gatewayScopes()),
        snapshot(upstream, false, config.upstreamScopes()),
        echo.checked(),
        true);
  }

  static Set<String> checks(boolean route, Set<String> scopes) {
    var checks =
        new LinkedHashSet<>(
            List.of(
                "signature",
                "alg",
                "typ",
                "iss",
                "exp",
                "aud",
                "sub_profile",
                "sub",
                "keycard_app_id"));
    if (route) checks.addAll(List.of("client_id", "target"));
    if (!scopes.isEmpty()) checks.add("scope");
    return checks;
  }

  private static Snapshot snapshot(Jwt jwt, boolean route, Set<String> scopes) {
    Map<String, Object> fields = new LinkedHashMap<>();
    for (String name : List.of("alg", "typ", "kid")) {
      if (jwt.getHeaders().get(name) instanceof String s) fields.put(name, s);
    }
    for (String name :
        List.of("sub_profile", "client_id", "keycard_app_id", "azp", "scope", "target")) {
      Object value = jwt.getClaims().get(name);
      if (value instanceof String
          || value instanceof List<?> list && list.stream().allMatch(String.class::isInstance))
        fields.put(name, value);
    }
    fields.put("iss", jwt.getClaimAsString("iss"));
    fields.put("aud", jwt.getAudience());
    fields.put("exp", jwt.getExpiresAt().getEpochSecond());
    if (jwt.getIssuedAt() != null) fields.put("iat", jwt.getIssuedAt().getEpochSecond());
    if (jwt.getNotBefore() != null) fields.put("nbf", jwt.getNotBefore().getEpochSecond());
    fields.put("sub", "User · redacted");
    if (jwt.getClaims().containsKey("act")) {
      Object actor = jwt.getClaims().get("act");
      fields.put(
          "act",
          actor instanceof Map<?, ?> map
                  && "app".equals(map.get("sub_profile"))
                  && map.get("sub") instanceof String id
              ? Map.of("sub_profile", "app", "sub", id)
              : "Present · redacted");
    }
    var checked = checks(route, scopes);
    if (jwt.getNotBefore() != null) checked.add("nbf");
    return new Snapshot(fields, checked, scopes);
  }
}
