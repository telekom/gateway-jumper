// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** Terminal inbound validation probe. The signed target is checked, never contacted. */
record KeycardGateway(KeycardProperties config, ReactiveJwtDecoder decoder) {
  Mono<ServerResponse> handle(ServerRequest request) {
    var headers = request.headers().header(HttpHeaders.AUTHORIZATION);
    if (headers.size() != 1 || !headers.getFirst().matches("(?i)Bearer [A-Za-z0-9._-]+")) {
      return unauthorized();
    }
    String bearer = headers.getFirst().substring(7);
    return Mono.defer(() -> decoder.decode(bearer))
        .timeout(Duration.ofSeconds(10))
        .onErrorResume(JwtException.class, ignored -> Mono.empty())
        .filter(this::validUser)
        .flatMap(this::authorize)
        .switchIfEmpty(unauthorized())
        .onErrorResume(
            TimeoutException.class,
            ignored -> ServerResponse.status(HttpStatus.GATEWAY_TIMEOUT).build());
  }

  private static Mono<ServerResponse> unauthorized() {
    return ServerResponse.status(HttpStatus.UNAUTHORIZED)
        .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer")
        .build();
  }

  private boolean validUser(Jwt token) {
    return token.getExpiresAt() != null
        && token.getExpiresAt().isAfter(Instant.now())
        && List.of(config.audience().toString()).equals(token.getAudience())
        && "user".equals(token.getClaims().get("sub_profile"))
        && token.getSubject() != null
        && !token.getSubject().isBlank();
  }

  private Mono<ServerResponse> authorize(Jwt token) {
    Map<String, Object> claims = token.getClaims();
    if (!config.caller().equals(claims.get("keycard_app_id"))
        || !config.spaClientId().equals(claims.get("client_id"))
        || !hasTarget(claims.get("target"))
        || !hasScopes(claims.get("scope"))) {
      return ServerResponse.status(HttpStatus.FORBIDDEN).build();
    }
    return ServerResponse.ok()
        .contentType(MediaType.APPLICATION_JSON)
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .bodyValue(Map.of("stage", "inbound", "validated", true, "upstreamCalled", false));
  }

  private boolean hasTarget(Object target) {
    String expected = config.expectedTarget().toString();
    return expected.equals(target)
        || (target instanceof List<?> targets
            && targets.stream().allMatch(String.class::isInstance)
            && targets.contains(expected));
  }

  private boolean hasScopes(Object claim) {
    return config.gatewayScopes().isEmpty()
        || (claim instanceof String scope
            && Arrays.asList(scope.split(" ")).containsAll(config.gatewayScopes()));
  }
}
