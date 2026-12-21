// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import java.net.ConnectException;
import java.net.UnknownHostException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.event.Level;
import org.springframework.core.codec.DecodingException;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;

/** One per subscription. Only local reason codes, statuses and timing enter the log. */
@Slf4j
final class KeycardRequestLog {
  static final String HEADER = "X-Keycard-Request-Id";

  enum Stage {
    T1,
    EXCHANGE,
    T2,
    UPSTREAM,
    ECHO
  }

  private final String id;
  private final KeycardProperties.Role role;
  private final long start = System.nanoTime();
  private volatile Stage stage;
  private volatile int peerStatus;

  KeycardRequestLog(ServerRequest request, KeycardProperties.Role role) {
    this.role = role;
    String forwarded = request.headers().firstHeader(HEADER);
    // The gateway always replaces browser-supplied IDs. Echo accepts only our UUID format.
    boolean echo = role == KeycardProperties.Role.ECHO;
    id =
        echo
                && forwarded != null
                && forwarded.matches(
                    "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
            ? forwarded
            : UUID.randomUUID().toString();
    request.exchange().getResponse().getHeaders().set(HEADER, id);
    stage = echo ? Stage.ECHO : Stage.T1;
  }

  String id() {
    return id;
  }

  void enter(Stage next) {
    if (log.isDebugEnabled()) write(Level.DEBUG, "stage_complete", 0, null);
    peerStatus = 0;
    stage = next;
  }

  void received(int status) {
    peerStatus = status;
  }

  void completed(ServerResponse response) {
    int status = response.statusCode().value();
    if (status < 400) write(Level.INFO, "success", status, null);
  }

  void cancelled() {
    write(Level.WARN, "cancelled", 0, null);
  }

  Mono<ServerResponse> reject(int status, String reason) {
    return reject(status, reason, null);
  }

  private Mono<ServerResponse> reject(int status, String reason, Throwable error) {
    write(status >= 500 ? Level.ERROR : Level.WARN, reason, status, error);
    var response = ServerResponse.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store");
    if (status == 401 && stage != Stage.UPSTREAM)
      response.header(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
    return response.build();
  }

  Mono<ServerResponse> failed(Throwable error) {
    if (error instanceof Failure failure) return reject(failure.status, failure.getMessage());
    // Decoder and HTTP exceptions may include raw JWTs, response bodies or request details.
    // Classify without ever attaching their message, stack trace or suppressed exceptions.
    for (Throwable cause = error; cause != null; cause = cause.getCause()) {
      if (cause instanceof TimeoutException) return reject(504, "timeout", cause);
      if (cause instanceof UnknownHostException) return reject(502, "dns_failed", cause);
      if (cause instanceof SSLException) return reject(502, "tls_failed", cause);
      if (cause instanceof ConnectException) return reject(502, "connect_failed", cause);
      if (cause instanceof DataBufferLimitException)
        return reject(502, "response_too_large", cause);
      if (cause instanceof WebClientResponseException http) {
        received(http.getStatusCode().value());
        return reject(502, "jwks_http_error", cause);
      }
    }
    if (error instanceof JwtException) {
      String reason =
          error instanceof JwtValidationException
              ? "jwt_claim_validation_failed"
              : "jwt_verification_failed";
      return reject(stage == Stage.T2 ? 502 : 401, reason, error);
    }
    if (error instanceof DecodingException) return reject(502, "response_decode_failed", error);
    return reject(502, "unexpected_failure", error);
  }

  private void write(Level level, String reason, int status, Throwable error) {
    var event =
        log.atLevel(level)
            .addKeyValue("request_id", id)
            .addKeyValue("role", role.name())
            .addKeyValue("stage", stage.name())
            .addKeyValue("reason", reason)
            .addKeyValue("elapsed_ms", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    if (status != 0) event.addKeyValue("status", status);
    if (peerStatus != 0) event.addKeyValue("peer_status", peerStatus);
    if (error != null) event.addKeyValue("exception_type", error.getClass().getSimpleName());
    event.log("Keycard {} {}: {}", role, stage, reason);
  }

  /** Only pass fixed diagnostic labels here, never input or exception text. */
  static final class Failure extends RuntimeException {
    final int status;

    Failure(int status, String reason) {
      super(reason, null, false, false);
      this.status = status;
    }
  }
}
