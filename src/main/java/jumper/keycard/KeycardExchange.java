// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import jumper.keycard.KeycardRequestLog.Failure;
import jumper.keycard.KeycardRequestLog.Stage;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** A fresh delegation for each request. The application's OAuth cache does not key on T1. */
final class KeycardExchange {
  private static final String ACCESS_TOKEN = "urn:ietf:params:oauth:token-type:access_token";
  private static final String TOKEN_EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange";
  private final KeycardProperties config;
  private final WebClient client;
  private final ReactiveJwtDecoder decoder;
  private final String basicAuth;

  KeycardExchange(
      KeycardProperties config,
      WebClient client,
      ReactiveJwtDecoder decoder,
      String clientId,
      String clientSecret) {
    this.config = config;
    this.client = client;
    this.decoder = decoder;
    if (clientId.isBlank() || clientSecret.isBlank()) {
      throw new IllegalArgumentException("Missing gateway OAuth credentials");
    }
    basicAuth =
        HttpHeaders.encodeBasicAuth(
            URLEncoder.encode(clientId, StandardCharsets.UTF_8),
            URLEncoder.encode(clientSecret, StandardCharsets.UTF_8),
            StandardCharsets.US_ASCII);
  }

  Mono<ServerResponse> forward(Jwt t1, KeycardRequestLog audit) {
    audit.enter(Stage.EXCHANGE);
    var form =
        BodyInserters.fromFormData("grant_type", TOKEN_EXCHANGE)
            .with("subject_token_type", ACCESS_TOKEN)
            .with("subject_token", t1.getTokenValue())
            .with("resource", config.expectedTarget().toString());
    if (!config.upstreamScopes().isEmpty()) {
      form.with("scope", String.join(" ", config.upstreamScopes()));
    }
    return client
        .post()
        .uri(config.issuer().resolve("/oauth/2/token"))
        .headers(h -> h.setBasicAuth(basicAuth))
        .body(form)
        .exchangeToMono(response -> readGrant(response, audit))
        .switchIfEmpty(Mono.error(new Failure(502, "empty_exchange_response")))
        .flatMap(
            response -> {
              response.validate();
              audit.enter(Stage.T2);
              return decoder.decode(response.access_token());
            })
        .switchIfEmpty(Mono.error(new Failure(502, "empty_token")))
        .flatMap(
            t2 -> {
              KeycardGateway.requireUser(t2, config.expectedTarget(), 502);
              if (!t1.getSubject().equals(t2.getSubject()))
                throw new Failure(502, "subject_mismatch");
              KeycardGateway.requireUpstream(config, t2, 502);
              audit.enter(Stage.UPSTREAM);
              return callEcho(t1, t2, audit);
            })
        .timeout(Duration.ofSeconds(15));
  }

  private Mono<TokenResponse> readGrant(ClientResponse response, KeycardRequestLog audit) {
    audit.received(response.statusCode().value());
    return switch (response.statusCode().value()) {
      case 200 -> response.bodyToMono(TokenResponse.class);
      case 400, 403 ->
          response
              .bodyToMono(OAuthError.class)
              .map(OAuthError::reason)
              .onErrorReturn("exchange_rejected")
              .defaultIfEmpty("exchange_rejected")
              .flatMap(reason -> Mono.error(new Failure(403, reason)));
      case 401 -> Mono.error(new Failure(502, "gateway_auth_rejected"));
      case 429 -> Mono.error(new Failure(502, "exchange_rate_limited"));
      default -> Mono.error(new Failure(502, "exchange_http_error"));
    };
  }

  private Mono<ServerResponse> callEcho(Jwt t1, Jwt t2, KeycardRequestLog audit) {
    // A new request carries only the upstream bearer. Never copy browser or routing headers.
    return client
        .get()
        .uri(config.expectedTarget())
        .header(KeycardRequestLog.HEADER, audit.id())
        .headers(h -> h.setBearerAuth(t2.getTokenValue()))
        .exchangeToMono(
            response -> {
              var status = response.statusCode();
              audit.received(status.value());
              if (status.is3xxRedirection()) return audit.reject(502, "upstream_redirect");
              if (!status.is2xxSuccessful())
                return audit.reject(status.value(), "upstream_http_error");
              var result =
                  ServerResponse.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store");
              // Return only the Echo contract, never arbitrary headers or a reflected Authorization
              // value.
              return response
                  .bodyToMono(EchoResult.class)
                  .filter(echo -> echo.validFor(config, t2.getNotBefore() != null))
                  .switchIfEmpty(Mono.error(new Failure(502, "invalid_echo_result")))
                  .flatMap(
                      echo ->
                          result
                              .contentType(MediaType.APPLICATION_JSON)
                              .bodyValue(ValidationReport.success(config, t1, t2, echo)));
            });
  }

  private record OAuthError(String error) {
    String reason() {
      // The server can return arbitrary text, even in the error field.
      return switch (error) {
        case "invalid_grant" -> "invalid_grant";
        case "invalid_target" -> "invalid_target";
        case "invalid_scope" -> "invalid_scope";
        case "invalid_client" -> "invalid_client";
        case "invalid_request" -> "invalid_request";
        case "access_denied" -> "access_denied";
        case "unauthorized_client" -> "unauthorized_client";
        case "unsupported_grant_type" -> "unsupported_grant_type";
        case "consent_required" -> "consent_required";
        case null, default -> "exchange_rejected";
      };
    }

    @Override
    public String toString() {
      return "OAuthError[redacted]";
    }
  }

  private record TokenResponse(String access_token, String token_type, String issued_token_type) {
    void validate() {
      if (!"Bearer".equalsIgnoreCase(token_type)) throw new Failure(502, "invalid_token_type");
      if (!ACCESS_TOKEN.equals(issued_token_type))
        throw new Failure(502, "invalid_issued_token_type");
      if (access_token == null || access_token.isBlank())
        throw new Failure(502, "missing_access_token");
    }

    @Override
    public String toString() {
      return "TokenResponse[redacted]";
    }
  }
}
