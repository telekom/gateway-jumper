// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** Validates the incoming user token independently in each process. */
record KeycardGateway(
    KeycardProperties config,
    ReactiveJwtDecoder decoder,
    BiFunction<Jwt, KeycardRequestLog, Mono<ServerResponse>> authorized) {
  Mono<ServerResponse> handle(ServerRequest request) {
    return Mono.defer(
        () -> {
          var audit = new KeycardRequestLog(request, config.role());
          return Mono.defer(() -> authenticate(request, audit))
              .onErrorResume(audit::failed)
              .doOnNext(audit::completed)
              .doOnCancel(audit::cancelled);
        });
  }

  private Mono<ServerResponse> authenticate(ServerRequest request, KeycardRequestLog audit) {
    var headers = request.headers().header(HttpHeaders.AUTHORIZATION);
    if (headers.isEmpty()) return audit.reject(401, "missing_bearer");
    if (headers.size() != 1 || !headers.getFirst().matches("(?i)Bearer [A-Za-z0-9._-]+")) {
      return audit.reject(401, "invalid_bearer_header");
    }
    String bearer = headers.getFirst().substring(7);
    return Mono.defer(() -> decoder.decode(bearer))
        .timeout(Duration.ofSeconds(10))
        .switchIfEmpty(Mono.error(new KeycardRequestLog.Failure(401, "empty_token")))
        .flatMap(token -> authorize(token, audit));
  }

  static void requireUser(Jwt token, URI audience, int status) {
    if (token.getExpiresAt() == null) throw new KeycardRequestLog.Failure(status, "missing_expiry");
    if (!token.getExpiresAt().isAfter(Instant.now()))
      throw new KeycardRequestLog.Failure(status, "expired");
    if (!List.of(audience.toString()).equals(token.getAudience()))
      throw new KeycardRequestLog.Failure(status, "audience_mismatch");
    if (!"user".equals(token.getClaims().get("sub_profile")))
      throw new KeycardRequestLog.Failure(status, "not_user");
    if (token.getSubject() == null || token.getSubject().isBlank())
      throw new KeycardRequestLog.Failure(status, "missing_subject");
  }

  private Mono<ServerResponse> authorize(Jwt token, KeycardRequestLog audit) {
    Map<String, Object> claims = token.getClaims();
    if (config.role() == KeycardProperties.Role.ECHO) {
      requireUser(token, config.expectedTarget(), 401);
      requireUpstream(config, token, 403);
    } else {
      requireUser(token, config.audience(), 401);
      if (!config.caller().equals(claims.get("keycard_app_id")))
        return audit.reject(403, "spa_app_mismatch");
      if (!config.spaClientId().equals(claims.get("client_id")))
        return audit.reject(403, "spa_client_mismatch");
      if (!hasTarget(claims.get("target"))) return audit.reject(403, "target_mismatch");
      if (!hasScopes(token, config.gatewayScopes()))
        return audit.reject(403, "gateway_scope_missing");
    }
    return authorized.apply(token, audit);
  }

  static void requireUpstream(KeycardProperties config, Jwt token, int status) {
    if (!config.gatewayApplication().equals(token.getClaims().get("keycard_app_id")))
      throw new KeycardRequestLog.Failure(status, "gateway_app_mismatch");
    if (!hasScopes(token, config.upstreamScopes()))
      throw new KeycardRequestLog.Failure(status, "upstream_scope_missing");
  }

  static Mono<ServerResponse> echo(Jwt token) {
    return ServerResponse.ok()
        .contentType(MediaType.APPLICATION_JSON)
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .bodyValue(EchoResult.success(token.getAudience().getFirst()));
  }

  private boolean hasTarget(Object target) {
    String expected = config.expectedTarget().toString();
    return expected.equals(target)
        || (target instanceof List<?> targets
            && targets.stream().allMatch(String.class::isInstance)
            && targets.contains(expected));
  }

  private static boolean hasScopes(Jwt token, Set<String> scopes) {
    return scopes.isEmpty()
        || (token.getClaims().get("scope") instanceof String scope
            && Arrays.asList(scope.split(" ")).containsAll(scopes));
  }
}
