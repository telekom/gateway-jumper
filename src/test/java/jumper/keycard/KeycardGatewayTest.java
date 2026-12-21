// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.net.URI;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.WebClient;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "jumper.security.dir=/not-mounted",
      "jumper.keycard.issuer=https://zone.example.invalid",
      "jumper.keycard.jwks=https://zone.example.invalid/keys",
      "jumper.keycard.audience=https://gateway.example.invalid/echo/v1",
      "jumper.keycard.expected-target=https://api.example.invalid/api/v1",
      "jumper.keycard.caller=urn:test:spa",
      "jumper.keycard.spa-client-id=pilot-pkce",
      "jumper.keycard.bff-caller=urn:test:bff",
      "jumper.keycard.bff-client-id=pilot-confidential",
      "jumper.keycard.gateway-application=urn:test:gateway",
      "jumper.keycard.client-id=gateway",
      "jumper.keycard.client-secret=test-only"
    })
@ActiveProfiles({"test", "keycard"})
@AutoConfigureWebTestClient(timeout = "PT15S")
class KeycardGatewayTest {
  private static final String ISSUER = "https://zone.example.invalid";
  private static final String ROUTE = "https://gateway.example.invalid/echo/v1";
  private static final String API = "https://api.example.invalid/api/v1";
  private static final WireMockServer server = new WireMockServer(options().dynamicPort());
  private static RSAKey key;
  private static final AtomicInteger echoCalls = new AtomicInteger();
  @Autowired WebTestClient browser;
  @TestBean WebClient keycardWebClient;
  private final Logger logger = (Logger) LoggerFactory.getLogger(KeycardRequestLog.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

  static WebClient keycardWebClient() throws Exception {
    server.start();
    key = new RSAKeyGenerator(2048).keyID("pilot").generate();
    WebClient client =
        new KeycardConfiguration()
            .keycardWebClient()
            .mutate()
            .filter(
                (request, next) -> {
                  URI url = request.url();
                  assertThat(url.toString()).isIn(ISSUER + "/keys", ISSUER + "/oauth/2/token", API);
                  if (url.getPath().equals("/keys"))
                    assertThat(request.headers().getFirst("Authorization")).isNull();
                  if (url.toString().equals(API)) {
                    assertThat(request.headers().getFirst("Cookie")).isNull();
                    assertThat(request.headers().getFirst("X-Remote-Api-Url")).isNull();
                    echoCalls.incrementAndGet();
                  }
                  return next.exchange(
                      ClientRequest.from(request)
                          .url(URI.create(server.baseUrl() + url.getRawPath()))
                          .build());
                })
            .build();
    return client;
  }

  @BeforeEach
  void reset() {
    logs.start();
    logger.addAppender(logs);
    echoCalls.set(0);
    server.resetAll();
    server.stubFor(
        get("/keys").willReturn(okJson("{\"keys\":[" + key.toPublicJWK().toJSONString() + "]}")));
  }

  @AfterEach
  void removeLogCapture() {
    logger.detachAppender(logs);
    logs.stop();
  }

  private List<Map<String, Object>> events(String requestId) {
    return logs.list.stream()
        .filter(event -> event.getLevel().isGreaterOrEqual(ch.qos.logback.classic.Level.INFO))
        .map(
            event ->
                event.getKeyValuePairs().stream()
                    .collect(Collectors.toMap(kv -> kv.key, kv -> kv.value)))
        .filter(fields -> requestId.equals(fields.get("request_id")))
        .toList();
  }

  @AfterAll
  static void stop() {
    server.stop();
  }

  private JWTClaimsSet.Builder claims(String audience, String user) {
    return new JWTClaimsSet.Builder()
        .issuer(ISSUER)
        .subject(user)
        .audience(audience)
        .expirationTime(Date.from(Instant.now().plusSeconds(300)))
        .claim("sub_profile", "user")
        .claim("keycard_app_id", "urn:test:spa")
        .claim("client_id", "pilot-pkce")
        .claim("target", List.of(API));
  }

  private String sign(JWTClaimsSet.Builder claims) throws Exception {
    return sign(claims, new JOSEObjectType("at+jwt"));
  }

  private String sign(JWTClaimsSet.Builder claims, JOSEObjectType type) throws Exception {
    var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("pilot").type(type).build(),
            claims.build());
    jwt.sign(new RSASSASigner(key));
    return jwt.serialize();
  }

  private WebTestClient.ResponseSpec call(String bearer) {
    return browser
        .get()
        .uri("/echo/v1")
        .headers(h -> h.setBearerAuth(bearer))
        .header("X-Remote-Api-Url", "https://ignored.invalid")
        .header("Cookie", "ignore=me")
        .exchange();
  }

  private JWTClaimsSet.Builder upstream(String user) {
    return claims(API, user)
        .claim("keycard_app_id", "urn:test:gateway")
        .claim("client_id", "gateway");
  }

  private void grant(String input, String output) {
    stubEcho(output, false);
    server.stubFor(
        post("/oauth/2/token")
            .withBasicAuth("gateway", "test-only")
            .withFormParam("grant_type", equalTo("urn:ietf:params:oauth:grant-type:token-exchange"))
            .withFormParam(
                "subject_token_type", equalTo("urn:ietf:params:oauth:token-type:access_token"))
            .withFormParam("subject_token", equalTo(input))
            .withFormParam("resource", equalTo(API))
            .withFormParam("scope", absent())
            .withFormParam("client_secret", absent())
            .withHeader("Cookie", absent())
            .withHeader("X-Remote-Api-Url", absent())
            .willReturn(
                okJson(
                    """
                    {"issued_token_type":"urn:ietf:params:oauth:token-type:access_token",
                     "token_type":"Bearer", "access_token":"%s"}
                    """
                        .formatted(output))));
  }

  @Test
  void rejectsMissingOrGenericTokenTypesBeforeExchangeOrForwarding() throws Exception {
    // arrange
    var user = claims(ROUTE, "alice");
    var input = sign(user);
    grant(input, sign(upstream("alice"), JOSEObjectType.JWT));

    // act
    var generic = call(sign(user, JOSEObjectType.JWT));
    var missing = call(sign(user, null));
    var invalidUpstream = call(input);

    // assert
    generic.expectStatus().isUnauthorized();
    missing.expectStatus().isUnauthorized();
    invalidUpstream.expectStatus().isEqualTo(502);
    server.verify(1, postRequestedFor(urlEqualTo("/oauth/2/token")));
    assertThat(echoCalls.get()).isZero();
  }

  @Test
  void gatewayAndEchoShareOneGeneratedRequestId() throws Exception {
    String input = sign(claims(ROUTE, "private-pilot"));
    String output = sign(upstream("private-pilot"));
    grant(input, output);
    String supplied = "0f4b445e-6bb0-4179-a7ef-458c27649176";
    var result =
        browser
            .get()
            .uri("/echo/v1")
            .header("X-Keycard-Request-Id", supplied)
            .headers(h -> h.setBearerAuth(input))
            .exchange()
            .expectStatus()
            .isOk()
            .returnResult(String.class);
    String id = result.getResponseHeaders().getFirst("X-Keycard-Request-Id");
    assertThat(id).isNotBlank().isNotEqualTo(supplied);
    var trace = events(id);
    server.verify(
        getRequestedFor(urlEqualTo("/api/v1")).withHeader(KeycardRequestLog.HEADER, equalTo(id)));
    assertThat(trace).hasSize(1);
    assertThat(trace.get(0))
        .containsEntry("role", "GATEWAY")
        .containsEntry("stage", "UPSTREAM")
        .containsEntry("peer_status", 200)
        .containsEntry("reason", "success")
        .containsKey("elapsed_ms");
    assertNoSensitiveLogs(input, output, "private-pilot", supplied);
  }

  private void assertNoSensitiveLogs(String... forbidden) {
    assertThat(logs.list)
        .isNotEmpty()
        .allSatisfy(
            event -> {
              assertThat(event.getThrowableProxy()).isNull();
              assertThat(event.getFormattedMessage() + event.getKeyValuePairs())
                  .doesNotContain(forbidden)
                  .doesNotContain("test-only", "Bearer ", "Basic ", "Z2F0ZXdheTp0ZXN0LW9ubHk=");
            });
  }

  @Test
  void distinguishesT1ExchangeAndT2ErrorsWithoutLoggingData() throws Exception {
    String input = sign(claims(ROUTE, "private-pilot"));
    String output = sign(upstream("different-pilot"));
    String wrongTarget =
        sign(claims(ROUTE, "private-pilot").claim("target", List.of("sensitive-target")));
    var first = call(wrongTarget).expectStatus().isForbidden().returnResult(String.class);
    String firstId = first.getResponseHeaders().getFirst(KeycardRequestLog.HEADER);
    assertThat(events(firstId))
        .singleElement()
        .satisfies(
            event ->
                assertThat(event)
                    .containsEntry("stage", "T1")
                    .containsEntry("reason", "target_mismatch")
                    .containsEntry("status", 403));
    server.stubFor(
        post("/oauth/2/token").willReturn(aResponse().withStatus(401).withBody("sensitive-body")));
    var second = call(input).expectStatus().isEqualTo(502).returnResult(String.class);
    String secondId = second.getResponseHeaders().getFirst(KeycardRequestLog.HEADER);
    assertThat(secondId).isNotEqualTo(firstId);
    assertThat(events(secondId))
        .singleElement()
        .satisfies(
            event ->
                assertThat(event)
                    .containsEntry("stage", "EXCHANGE")
                    .containsEntry("reason", "gateway_auth_rejected")
                    .containsEntry("peer_status", 401)
                    .containsEntry("status", 502));
    grant(input, output);
    var third = call(input).expectStatus().isEqualTo(502).returnResult(String.class);
    assertThat(events(third.getResponseHeaders().getFirst(KeycardRequestLog.HEADER)))
        .singleElement()
        .satisfies(
            event ->
                assertThat(event)
                    .containsEntry("stage", "T2")
                    .containsEntry("reason", "subject_mismatch"));
    server.stubFor(post("/oauth/2/token").willReturn(okJson("{bad-json-sensitive-body")));
    call(input).expectStatus().isEqualTo(502).expectBody().isEmpty();
    assertThat(logs.list)
        .anyMatch(event -> event.getFormattedMessage().contains("response_decode_failed"));
    assertNoSensitiveLogs(
        input,
        output,
        wrongTarget,
        "private-pilot",
        "different-pilot",
        "sensitive-body",
        "sensitive-target");
  }

  @Test
  void onlyKnownOAuthCodesEnterLogs() throws Exception {
    String input = sign(claims(ROUTE, "private-pilot"));
    for (String code : List.of("invalid_target", "sensitive-value")) {
      server.stubFor(
          post("/oauth/2/token")
              .willReturn(
                  aResponse()
                      .withStatus(400)
                      .withHeader("Content-Type", "application/json")
                      .withBody(
                          """
                          {"error":"%s","error_description":"private-description"}
                          """
                              .formatted(code))));
      var result = call(input).expectStatus().isForbidden().expectBody().isEmpty();
      assertThat(result.getResponseHeaders().getFirst("X-Keycard-Failure"))
          .isEqualTo("EXCHANGE:exchange_failed");
      var id = result.getResponseHeaders().getFirst(KeycardRequestLog.HEADER);
      assertThat(events(id))
          .singleElement()
          .satisfies(
              event ->
                  assertThat(event)
                      .containsEntry("stage", "EXCHANGE")
                      .containsEntry("peer_status", 400)
                      .containsEntry(
                          "reason",
                          code.equals("invalid_target") ? "invalid_target" : "exchange_rejected"));
    }
    assertNoSensitiveLogs(input, "private-pilot", "sensitive-value", "private-description");
  }

  @Test
  void exchangesEveryCallAndReturnsOnlyAnIndependentlyValidatedEchoResult() throws Exception {
    for (String pilot : List.of("alice", "bob", "alice")) {
      String t1 = sign(claims(ROUTE, pilot));
      var t2 =
          sign(
              upstream(pilot)
                  .claim("email", "private@example.invalid")
                  .claim(
                      "act",
                      Map.of("sub_profile", "app", "sub", "gateway", "private", "sensitive")));
      grant(t1, t2);
      call(t1)
          .expectStatus()
          .isOk()
          .expectBody(String.class)
          .value(
              body ->
                  assertThat(body)
                      .contains(
                          "\"sameSubject\":true",
                          "\"echoChecks\"",
                          "\"t1\"",
                          "\"t2\"",
                          "\"act\"",
                          ROUTE,
                          API,
                          "at+jwt")
                      .doesNotContain(t1, t2, pilot, "sensitive", "private@example.invalid"));
    }
    server.verify(3, postRequestedFor(urlEqualTo("/oauth/2/token")));
    assertThat(echoCalls.get()).isEqualTo(3);
  }

  @Test
  void acceptsTheBffPairForTheSameRouteAndExchangesItsT1() throws Exception {
    String input =
        sign(
            claims(ROUTE, "alice")
                .claim("keycard_app_id", "urn:test:bff")
                .claim("client_id", "pilot-confidential"));
    grant(input, sign(upstream("alice")));
    call(input)
        .expectStatus()
        .isOk()
        .expectBody(String.class)
        .value(
            body ->
                assertThat(body)
                    .contains("urn:test:bff", "pilot-confidential", "\"sameSubject\":true")
                    .doesNotContain(input));
    server.verify(1, postRequestedFor(urlEqualTo("/oauth/2/token")));
    assertThat(echoCalls.get()).isOne();
  }

  @Test
  void rejectsCrossedCallerPairsAndBffWithWrongTargetBeforeExchange() throws Exception {
    for (var invalid :
        List.of(
            claims(ROUTE, "alice").claim("keycard_app_id", "urn:test:bff"),
            claims(ROUTE, "alice").claim("client_id", "pilot-confidential"),
            claims(ROUTE, "alice").claim("keycard_app_id", "urn:test:bff").claim("client_id", null),
            claims(ROUTE, "alice")
                .claim("keycard_app_id", "urn:test:bff")
                .claim("client_id", "pilot-confidential")
                .claim("target", List.of(API + "-other")))) {
      call(sign(invalid)).expectStatus().isForbidden();
    }
    server.verify(0, postRequestedFor(anyUrl()));
    assertThat(echoCalls.get()).isZero();
  }

  @Test
  void rejectsInvalidIdentityAndRouteOnEveryRequest() throws Exception {
    browser.get().uri("/echo/v1").exchange().expectStatus().isUnauthorized();
    call("not-a-jwt").expectStatus().isUnauthorized();
    for (var invalid :
        List.of(
            claims(API, "alice"),
            claims(ROUTE, "alice").issuer("https://other.invalid"),
            claims(ROUTE, "alice").expirationTime(Date.from(Instant.now().minusSeconds(1))),
            claims(ROUTE, "alice").expirationTime(null),
            claims(ROUTE, ""),
            claims(ROUTE, "alice").claim("sub_profile", "app"),
            claims(ROUTE, "alice").audience(List.of(ROUTE, API)))) {
      call(sign(invalid)).expectStatus().isUnauthorized();
    }
    for (var invalid :
        List.of(
            claims(ROUTE, "alice").claim("target", List.of(API + "-other")),
            claims(ROUTE, "alice").claim("target", null),
            claims(ROUTE, "alice").claim("keycard_app_id", "urn:test:mcp"),
            claims(ROUTE, "alice").claim("client_id", "other-pkce"))) {
      call(sign(invalid)).expectStatus().isForbidden();
    }
    server.verify(0, postRequestedFor(anyUrl()));
    assertThat(echoCalls.get()).isZero();
  }

  @Test
  void invalidOrMismatchedT2NeverReachesEcho() throws Exception {
    String input = sign(claims(ROUTE, "alice"));
    for (var invalid :
        List.of(
            upstream("bob"),
            upstream("alice").audience(ROUTE),
            upstream("alice").claim("sub_profile", "app"),
            upstream("alice").claim("keycard_app_id", "urn:test:spa"),
            upstream("alice").issuer("https://other.invalid"),
            upstream("alice").expirationTime(Date.from(Instant.now().minusSeconds(2))))) {
      grant(input, sign(invalid));
      call(input).expectStatus().isEqualTo(502).expectBody().isEmpty();
    }
    grant(input, "bad-jwt");
    call(input).expectStatus().isEqualTo(502);
    assertThat(echoCalls.get()).isZero();
  }

  @Test
  void deniedOrBrokenExchangeHasNoFallback() throws Exception {
    String input = sign(claims(ROUTE, "alice"));
    server.stubFor(post("/oauth/2/token").willReturn(forbidden().withBody("private")));
    call(input).expectStatus().isForbidden().expectBody().isEmpty();
    server.stubFor(post("/oauth/2/token").willReturn(okJson("{}")));
    call(input).expectStatus().isEqualTo(502).expectBody().isEmpty();
    server.stubFor(
        post("/oauth/2/token").willReturn(aResponse().withStatus(302).withHeader("Location", API)));
    call(input).expectStatus().isEqualTo(502);
    assertThat(echoCalls.get()).isZero();
  }

  private void stubEcho(String output, boolean scoped) {
    stubEvidence(
        output, scoped, "{{request.headers.X-Keycard-Request-Id}}", EchoResult.fingerprint(output));
  }

  private void stubEvidence(String output, boolean scoped, String id, String digest) {
    server.stubFor(
        get("/api/v1")
            .withHeader("Authorization", equalTo("Bearer " + output))
            .willReturn(
                okJson(
                        """
                        {"audience":"https://api.example.invalid/api/v1","validated":true,"requestId":"%s","tokenSha256":"%s",
                         "checked":["signature","alg","typ","iss","exp","aud","sub_profile","sub","keycard_app_id"%s]}
                        """
                            .formatted(id, digest, scoped ? ",\"scope\"" : ""))
                    .withTransformers("response-template")));
  }

  @Test
  void rejectsEvidenceForAnotherRequestOrToken() throws Exception {
    // arrange
    String t1 = sign(claims(ROUTE, "alice"));
    String t2 = sign(upstream("alice"));
    grant(t1, t2);
    // act
    stubEvidence(t2, false, "different-request", EchoResult.fingerprint(t2));
    var wrongRequest = call(t1);
    stubEvidence(t2, false, "{{request.headers.X-Keycard-Request-Id}}", EchoResult.fingerprint(t1));
    var wrongToken = call(t1);
    // assert
    wrongRequest.expectStatus().isEqualTo(502).expectBody().isEmpty();
    wrongToken.expectStatus().isEqualTo(502).expectBody().isEmpty();
  }

  @Test
  void rejectsIncompleteEchoEvidence() throws Exception {
    // arrange
    var input = sign(claims(ROUTE, "alice"));
    grant(input, sign(upstream("alice")));
    server.stubFor(
        get("/api/v1")
            .willReturn(
                okJson("{\"validated\":true,\"audience\":\"" + API + "\",\"checked\":[\"aud\"]}")));
    // act
    var response = call(input);
    // assert
    response
        .expectStatus()
        .isEqualTo(502)
        .expectHeader()
        .valueEquals("X-Keycard-Failure", "UPSTREAM:invalid_echo_result");
  }

  @Test
  void validatesGatewayAndUpstreamScopesSeparately() throws Exception {
    var config =
        new KeycardProperties(
            URI.create(ISSUER),
            URI.create(ISSUER + "/keys"),
            URI.create(ROUTE),
            URI.create(API),
            "urn:test:spa",
            "pilot-pkce",
            null,
            null,
            Set.of("echo:call"),
            Set.of("api:read"),
            "urn:test:gateway");
    var wiring = new KeycardConfiguration();
    var scoped =
        WebTestClient.bindToRouterFunction(
                wiring.keycardRoute(
                    config,
                    wiring.keycardDecoder(config, keycardWebClient),
                    keycardWebClient,
                    "gateway",
                    "test-only"))
            .build();
    String unconfiguredBff =
        sign(
            claims(ROUTE, "alice")
                .claim("scope", "echo:call")
                .claim("keycard_app_id", "urn:test:bff")
                .claim("client_id", "pilot-confidential"));
    scoped
        .get()
        .uri("/echo/v1")
        .header("Authorization", "Bearer " + unconfiguredBff)
        .exchange()
        .expectStatus()
        .isForbidden()
        .expectHeader()
        .valueEquals("X-Keycard-Failure", "T1:caller_app_mismatch");
    scoped
        .get()
        .uri("/echo/v1")
        .header("Authorization", "Bearer " + sign(claims(ROUTE, "alice")))
        .exchange()
        .expectStatus()
        .isForbidden();
    server.verify(0, postRequestedFor(anyUrl()));
    var input = sign(claims(ROUTE, "alice").claim("scope", "echo:call"));
    for (String scope : List.of("api:read-other", "api:read")) {
      var t2 = sign(upstream("alice").claim("scope", scope));
      stubEcho(t2, true);
      server.stubFor(
          post("/oauth/2/token")
              .withFormParam("scope", equalTo("api:read"))
              .willReturn(
                  okJson(
                      """
                      {"issued_token_type":"urn:ietf:params:oauth:token-type:access_token",
                       "token_type":"Bearer", "access_token":"%s"}
                      """
                          .formatted(t2))));
      scoped
          .get()
          .uri("/echo/v1")
          .header("Authorization", "Bearer " + input)
          .exchange()
          .expectStatus()
          .isEqualTo(scope.equals("api:read") ? 200 : 502);
    }
    assertThat(echoCalls.get()).isEqualTo(1);
  }

  @Test
  void rejectsAnUntrustedSignatureWithTheSameKeyId() throws Exception {
    var other = new RSAKeyGenerator(2048).keyID("pilot").generate();
    var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID("pilot")
                .type(new JOSEObjectType("at+jwt"))
                .build(),
            claims(ROUTE, "alice").build());
    jwt.sign(new RSASSASigner(other));
    call(jwt.serialize()).expectStatus().isUnauthorized();
  }

  @Test
  void bffRequiresTwoDistinctIdentifiers() {
    for (String[] pair :
        List.of(
            new String[] {"urn:test:bff", null},
            new String[] {null, "pilot-confidential"},
            new String[] {"urn:test:spa", "pilot-confidential"},
            new String[] {"urn:test:bff", "pilot-pkce"})) {
      assertThatThrownBy(
              () ->
                  new KeycardProperties(
                      URI.create(ISSUER),
                      URI.create(ISSUER + "/keys"),
                      URI.create(ROUTE),
                      URI.create(API),
                      "urn:test:spa",
                      "pilot-pkce",
                      pair[0],
                      pair[1],
                      null,
                      null,
                      "urn:test:gateway"))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("BFF");
    }
  }

  @Test
  void onlyTheConfiguredOperationIsExposed() {
    for (String path :
        List.of("/proxy/echo/v1", "/echo/v10", "/echo/v1/extra", "/echo/v1?other=true")) {
      browser.get().uri(path).exchange().expectStatus().isNotFound();
    }
    browser.post().uri("/echo/v1").exchange().expectStatus().isNotFound();
    assertThatThrownBy(
            () ->
                new KeycardProperties(
                    URI.create(ISSUER),
                    URI.create("https://other.invalid/keys"),
                    URI.create(ROUTE),
                    URI.create(API),
                    "urn:test:spa",
                    "pilot-pkce",
                    null,
                    null,
                    null,
                    null,
                    "urn:test:gateway"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
