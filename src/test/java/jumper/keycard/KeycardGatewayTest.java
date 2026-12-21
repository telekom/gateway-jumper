// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
      "jumper.keycard.spa-client-id=pilot-pkce"
    })
@ActiveProfiles({"test", "keycard"})
@AutoConfigureWebTestClient(timeout = "PT15S")
class KeycardGatewayTest {
  private static final String ISSUER = "https://zone.example.invalid";
  private static final String ROUTE = "https://gateway.example.invalid/echo/v1";
  private static final String API = "https://api.example.invalid/api/v1";
  private static final WireMockServer server = new WireMockServer(options().dynamicPort());
  private static RSAKey key;
  @Autowired WebTestClient browser;
  @TestBean WebClient keycardWebClient;

  static WebClient keycardWebClient() throws Exception {
    server.start();
    key = new RSAKeyGenerator(2048).keyID("pilot").generate();
    return WebClient.builder()
        .filter(
            (request, next) -> {
              URI url = request.url();
              assertThat(url.toString()).isEqualTo(ISSUER + "/keys");
              assertThat(request.headers().getFirst("Authorization")).isNull();
              return next.exchange(
                  ClientRequest.from(request)
                      .url(URI.create(server.baseUrl() + url.getRawPath()))
                      .build());
            })
        .build();
  }

  @BeforeEach
  void reset() {
    server.resetAll();
    server.stubFor(
        get("/keys").willReturn(okJson("{\"keys\":[" + key.toPublicJWK().toJSONString() + "]}")));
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
    var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("pilot").build(), claims.build());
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

  @Test
  void scopeFreePilotRespondsLocallyWithoutEchoingIdentityOrCredentials() throws Exception {
    for (String pilot : List.of("alice", "bob")) {
      call(sign(claims(ROUTE, pilot)))
          .expectStatus()
          .isOk()
          .expectBody()
          .json(
              """
              {"stage":"inbound","validated":true,"upstreamCalled":false}
              """,
              org.springframework.test.json.JsonCompareMode.STRICT);
    }
    server.verify(0, postRequestedFor(anyUrl()));
    server.verify(0, getRequestedFor(urlEqualTo("/api/v1")));
  }

  @Test
  void rejectsInvalidIdentityAndRouteOnEveryRequest() throws Exception {
    browser.get().uri("/echo/v1").exchange().expectStatus().isUnauthorized();
    call("not-a-jwt").expectStatus().isUnauthorized();
    call(sign(claims(ROUTE, "alice"))).expectStatus().isOk();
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
    server.verify(0, getRequestedFor(urlEqualTo("/api/v1")));
  }

  @Test
  void rejectsAnUntrustedSignatureWithTheSameKeyId() throws Exception {
    var other = new RSAKeyGenerator(2048).keyID("pilot").generate();
    var jwt =
        new SignedJWT(
            new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("pilot").build(),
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
                    null))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
