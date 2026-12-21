// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
// SPDX-License-Identifier: Apache-2.0
package jumper.keycard;

import java.util.Set;

/** The independent resource server confirms the checks it ran. */
record EchoResult(String audience, boolean validated, Set<String> checked) {
  boolean validFor(KeycardProperties config, boolean hasNotBefore) {
    var expected = ValidationReport.checks(false, config.upstreamScopes());
    if (hasNotBefore) expected.add("nbf");
    return validated
        && config.expectedTarget().toString().equals(audience)
        && expected.equals(checked);
  }
}
