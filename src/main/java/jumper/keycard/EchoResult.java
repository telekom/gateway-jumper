// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

/** Public result of the Echo operation. No bearer values, user IDs or incoming headers. */
record EchoResult(String stage, boolean validated, String audience, String subjectProfile) {
  static EchoResult success(String audience) {
    return new EchoResult("upstream", true, audience, "user");
  }

  boolean validFor(KeycardProperties config) {
    return equals(success(config.expectedTarget().toString()));
  }
}
