// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import org.springframework.security.oauth2.jwt.Jwt;

/** The independent resource server confirms the checks it ran. */
record EchoResult(
    String audience, boolean validated, Set<String> checked, String requestId, String tokenSha256) {
  boolean validFor(KeycardProperties config, Jwt t2, String expectedId) {
    var expected = ValidationReport.checks(false, config.upstreamScopes());
    if (t2.getNotBefore() != null) expected.add("nbf");
    return validated
        && expectedId.equals(requestId)
        && fingerprint(t2.getTokenValue()).equals(tokenSha256)
        && config.expectedTarget().toString().equals(audience)
        && expected.equals(checked);
  }

  static String fingerprint(String bearer) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(bearer.getBytes(StandardCharsets.US_ASCII)));
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }
}
