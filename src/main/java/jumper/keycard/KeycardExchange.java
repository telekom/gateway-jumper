// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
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

  Mono<ServerResponse> forward(Jwt t1) {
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
        .exchangeToMono(this::readGrant)
        .filter(TokenResponse::valid)
        .flatMap(response -> decoder.decode(response.access_token()))
        .filter(
            t2 ->
                KeycardGateway.validUser(t2, config.expectedTarget())
                    && t1.getSubject().equals(t2.getSubject())
                    && KeycardGateway.allowedUpstream(config, t2))
        .switchIfEmpty(Mono.error(new IllegalStateException("Invalid upstream grant")))
        .flatMap(this::callEcho)
        .timeout(Duration.ofSeconds(15))
        .onErrorResume(
            GrantDenied.class, ignored -> ServerResponse.status(HttpStatus.FORBIDDEN).build())
        .onErrorResume(
            TimeoutException.class,
            ignored -> ServerResponse.status(HttpStatus.GATEWAY_TIMEOUT).build())
        // Never propagate a token endpoint error body or a decoder exception to the caller.
        .onErrorResume(ignored -> ServerResponse.status(HttpStatus.BAD_GATEWAY).build());
  }

  private Mono<TokenResponse> readGrant(ClientResponse response) {
    return switch (response.statusCode().value()) {
      case 200 -> response.bodyToMono(TokenResponse.class);
      case 400, 403 -> Mono.error(new GrantDenied());
      default -> Mono.error(new IllegalStateException("Exchange unavailable"));
    };
  }

  private Mono<ServerResponse> callEcho(Jwt t2) {
    // A new request carries only the upstream bearer. Never copy browser or routing headers.
    return client
        .get()
        .uri(config.expectedTarget())
        .headers(h -> h.setBearerAuth(t2.getTokenValue()))
        .exchangeToMono(
            response -> {
              var status = response.statusCode();
              if (status.is3xxRedirection())
                return ServerResponse.status(HttpStatus.BAD_GATEWAY).build();
              var result =
                  ServerResponse.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store");
              if (!status.is2xxSuccessful()) return result.build();
              // Return only the Echo contract, never arbitrary headers or a reflected Authorization
              // value.
              return response
                  .bodyToMono(EchoResult.class)
                  .filter(echo -> echo.validFor(config))
                  .switchIfEmpty(Mono.error(new IllegalStateException("Unexpected Echo response")))
                  .flatMap(echo -> result.contentType(MediaType.APPLICATION_JSON).bodyValue(echo));
            });
  }

  private record TokenResponse(String access_token, String token_type, String issued_token_type) {
    boolean valid() {
      return "Bearer".equalsIgnoreCase(token_type)
          && ACCESS_TOKEN.equals(issued_token_type)
          && access_token != null
          && !access_token.isBlank();
    }

    @Override
    public String toString() {
      return "TokenResponse[redacted]";
    }
  }

  private static final class GrantDenied extends RuntimeException {}
}
