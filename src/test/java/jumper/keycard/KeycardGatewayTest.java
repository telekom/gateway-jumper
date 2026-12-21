// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.client.ClientRequest;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.RouterFunctions;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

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
      "jumper.keycard.role=gateway",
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
  private static DisposableServer echo;
  private static final AtomicInteger echoCalls = new AtomicInteger();
  @Autowired WebTestClient browser;
  @TestBean WebClient keycardWebClient;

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
                    return next.exchange(
                        ClientRequest.from(request)
                            .url(URI.create("http://127.0.0.1:" + echo.port() + url.getRawPath()))
                            .build());
                  }
                  return next.exchange(
                      ClientRequest.from(request)
                          .url(URI.create(server.baseUrl() + url.getRawPath()))
                          .build());
                })
            .build();
    var config =
        new KeycardProperties(
            URI.create(ISSUER),
            URI.create(ISSUER + "/keys"),
            URI.create(ROUTE),
            URI.create(API),
            null,
            null,
            null,
            null,
            "urn:test:gateway",
            KeycardProperties.Role.ECHO);
    var wiring = new KeycardConfiguration();
    var routes = wiring.echoRoute(config, wiring.keycardDecoder(config, client));
    echo =
        HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .handle(new ReactorHttpHandlerAdapter(RouterFunctions.toHttpHandler(routes)))
            .bindNow();
    return client;
  }

  @BeforeEach
  void reset() {
    echoCalls.set(0);
    server.resetAll();
    server.stubFor(
        get("/keys").willReturn(okJson("{\"keys\":[" + key.toPublicJWK().toJSONString() + "]}")));
  }

  @AfterAll
  static void stop() {
    if (echo != null) echo.disposeNow();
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
  void exchangesEveryCallAndReturnsOnlyAnIndependentlyValidatedEchoResult() throws Exception {
    for (String pilot : List.of("alice", "bob", "alice")) {
      String t1 = sign(claims(ROUTE, pilot));
      grant(t1, sign(upstream(pilot)));
      call(t1)
          .expectStatus()
          .isOk()
          .expectBody()
          .json(
              """
              {"stage":"upstream","validated":true,"subjectProfile":"user","audience":"https://api.example.invalid/api/v1"}
              """,
              org.springframework.test.json.JsonCompareMode.STRICT);
    }
    server.verify(3, postRequestedFor(urlEqualTo("/oauth/2/token")));
    assertThat(echoCalls.get()).isEqualTo(3);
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

  @Test
  void echoIndependentlyRejectsRouteTokenAndWrongActor() throws Exception {
    var upstreamClient =
        WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + echo.port()).build();
    upstreamClient
        .get()
        .uri("/api/v1")
        .header("Authorization", "Bearer " + sign(claims(ROUTE, "alice")))
        .exchange()
        .expectStatus()
        .isUnauthorized();
    upstreamClient
        .get()
        .uri("/api/v1")
        .header("Authorization", "Bearer " + sign(claims(API, "alice")))
        .exchange()
        .expectStatus()
        .isForbidden();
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
            Set.of("echo:call"),
            Set.of("api:read"),
            "urn:test:gateway",
            KeycardProperties.Role.GATEWAY);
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
                    "urn:test:gateway",
                    KeycardProperties.Role.GATEWAY))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
