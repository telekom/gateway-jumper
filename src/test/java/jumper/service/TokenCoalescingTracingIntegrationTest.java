// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.micrometer.context.ContextRegistry;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import jumper.Constants;
import jumper.model.TokenInfo;
import jumper.model.config.JumperConfig;
import jumper.model.config.OauthCredentials;
import jumper.util.TokenUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "jumper.warmup.enabled=false",
      "jumper.oauth.token-fetch.request-wait-timeout=15s",
      "jumper.oauth.token-fetch.overall-timeout=15s"
    })
@ActiveProfiles("test")
@AutoConfigureMetrics
@AutoConfigureTracing
@Import(TokenCoalescingTracingIntegrationTest.SpanRecorderConfiguration.class)
class TokenCoalescingTracingIntegrationTest {

  private static final String TRACE_ID_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  private static final String SPAN_ID_A = "1111111111111111";
  private static final String TARDIS_TRACE_ID_A = "tardis-trace-a";

  private static final String TRACE_ID_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
  private static final String SPAN_ID_B = "2222222222222222";
  private static final String TARDIS_TRACE_ID_B = "tardis-trace-b";

  private static final String SHARED_ACCESS_TOKEN = "shared-external-oauth-token";
  private static final int TOKEN_LIFETIME_SECONDS = 300;
  private static final int REFRESH_WINDOW_TOKEN_LIFETIME_SECONDS = 25;

  @LocalServerPort private int localPort;

  @Autowired private MeterRegistry meterRegistry;
  @Autowired private RecordingSpanProcessor spanProcessor;
  @Autowired private TokenCacheService tokenCacheService;

  private DisposableServer mockIdp;
  private DisposableServer mockProvider;
  private AtomicInteger idpCallCount;
  private volatile int firstTokenLifetimeSeconds;
  private CountDownLatch idpRequestArrived;
  private CompletableFuture<Void> releaseIdpResponse;
  private Map<String, CapturedProviderRequest> capturedProviderRequests;

  @BeforeEach
  void setUp() {
    spanProcessor.clear();
    idpCallCount = new AtomicInteger();
    idpRequestArrived = new CountDownLatch(1);
    releaseIdpResponse = new CompletableFuture<>();
    capturedProviderRequests = new ConcurrentHashMap<>();
    firstTokenLifetimeSeconds = TOKEN_LIFETIME_SECONDS;

    mockIdp =
        HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .handle(
                (req, res) -> {
                  int lifetime =
                      idpCallCount.incrementAndGet() == 1
                          ? firstTokenLifetimeSeconds
                          : TOKEN_LIFETIME_SECONDS;
                  String tokenResponseJson =
                      """
                      {"access_token":"%s","token_type":"bearer","expires_in":%d}
                      """
                          .formatted(SHARED_ACCESS_TOKEN, lifetime);
                  idpRequestArrived.countDown();
                  return Mono.fromFuture(releaseIdpResponse)
                      .then(
                          res.status(200)
                              .header("Content-Type", "application/json")
                              .sendString(Mono.just(tokenResponseJson))
                              .then());
                })
            .bindNow();

    mockProvider =
        HttpServer.create()
            .host("127.0.0.1")
            .port(0)
            .handle(
                (req, res) -> {
                  capturedProviderRequests.put(
                      req.uri(),
                      new CapturedProviderRequest(
                          req.requestHeaders().get(Constants.HEADER_X_B3_TRACE_ID),
                          req.requestHeaders().get(Constants.HEADER_X_B3_SPAN_ID),
                          req.requestHeaders().get(Constants.HEADER_AUTHORIZATION)));
                  return res.status(200)
                      .header("Content-Type", "application/json")
                      .sendString(Mono.just("{\"status\":\"ok\"}"))
                      .then();
                })
            .bindNow();
  }

  @AfterEach
  void tearDown() {
    releaseIdpResponse.complete(null);
    if (mockIdp != null) {
      mockIdp.disposeNow();
    }
    if (mockProvider != null) {
      mockProvider.disposeNow();
    }
  }

  @Test
  void coalescedTokenFetchPreservesEachRequestsTraceContext() throws Exception {
    WebClient client = WebClient.create("http://127.0.0.1:" + localPort);
    String remoteApiUrl = "http://127.0.0.1:" + mockProvider.port();
    String tokenEndpoint = "http://127.0.0.1:" + mockIdp.port() + "/token";
    String jumperConfigBase64 = buildExternalOauthJumperConfig(remoteApiUrl, tokenEndpoint);
    String consumerToken = TokenUtil.getConsumerAccessToken();

    CompletableFuture<ResponseEntity<String>> responseA =
        sendProxyRequest(
                client,
                "/req-a",
                remoteApiUrl,
                tokenEndpoint,
                jumperConfigBase64,
                consumerToken,
                TRACE_ID_A,
                SPAN_ID_A,
                TARDIS_TRACE_ID_A)
            .toFuture();

    assertThat(idpRequestArrived.await(5, TimeUnit.SECONDS))
        .as("first request should trigger the IdP token fetch")
        .isTrue();

    CompletableFuture<ResponseEntity<String>> responseB =
        sendProxyRequest(
                client,
                "/req-b",
                remoteApiUrl,
                tokenEndpoint,
                jumperConfigBase64,
                consumerToken,
                TRACE_ID_B,
                SPAN_ID_B,
                TARDIS_TRACE_ID_B)
            .toFuture();

    await()
        .during(Duration.ofMillis(50))
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(activeWaiterCount()).isEqualTo(2.0));

    releaseIdpResponse.complete(null);

    assertThat(responseA.get(5, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);
    assertThat(responseB.get(5, TimeUnit.SECONDS).getStatusCode().value()).isEqualTo(200);

    assertThat(idpCallCount)
        .as("both concurrent requests should coalesce onto one IdP token fetch")
        .hasValue(1);

    CapturedProviderRequest providerA = capturedProviderRequests.get("/req-a");
    CapturedProviderRequest providerB = capturedProviderRequests.get("/req-b");
    assertThat(providerA).isNotNull();
    assertThat(providerB).isNotNull();
    assertThat(providerA.authorization()).isEqualTo("Bearer " + SHARED_ACCESS_TOKEN);
    assertThat(providerB.authorization()).isEqualTo("Bearer " + SHARED_ACCESS_TOKEN);

    assertThat(providerA.b3TraceId())
        .as("request A provider call should carry request A's B3 trace ID")
        .isEqualTo(TRACE_ID_A);
    assertThat(providerB.b3TraceId())
        .as("request B provider call should carry request B's B3 trace ID")
        .isEqualTo(TRACE_ID_B);

    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              SpanData incomingA = findIncomingSpan(TRACE_ID_A);
              SpanData incomingB = findIncomingSpan(TRACE_ID_B);
              SpanData outgoingA = findProviderSpanByTardisTraceId(TARDIS_TRACE_ID_A);
              SpanData outgoingB = findProviderSpanByTardisTraceId(TARDIS_TRACE_ID_B);
              SpanData idpSpan = findIdpSpan();

              assertThat(incomingA).isNotNull();
              assertThat(incomingB).isNotNull();
              assertThat(outgoingA).isNotNull();
              assertThat(outgoingB).isNotNull();
              assertThat(idpSpan).isNotNull();

              assertThat(idpSpan.getTraceId())
                  .as("IdP token fetch should remain under the triggering request's trace")
                  .isEqualTo(TRACE_ID_A);
              assertThat(idpSpan.getParentSpanId())
                  .as("IdP token fetch should remain a child of the triggering incoming span")
                  .isEqualTo(incomingA.getSpanId());

              assertThat(outgoingA.getTraceId()).isEqualTo(TRACE_ID_A);
              assertThat(outgoingA.getParentSpanId())
                  .as("request A provider span must be a child of request A's incoming span")
                  .isEqualTo(incomingA.getSpanId());
              assertThat(outgoingA.getSpanId()).isEqualTo(providerA.b3SpanId());

              assertThat(outgoingB.getTraceId()).isEqualTo(TRACE_ID_B);
              assertThat(outgoingB.getParentSpanId())
                  .as("request B provider span must be a child of request B's incoming span")
                  .isEqualTo(incomingB.getSpanId());
              assertThat(outgoingB.getSpanId()).isEqualTo(providerB.b3SpanId());
            });
  }

  @Test
  void coalescedWaitersRestoreTheirOwnThreadLocalsWhenSharedFetchCompletes() {
    String contextKey = "token-coalescing-test.request-id";
    String tokenKey = "token-coalescing-test.token-key";
    ThreadLocal<String> requestId = new ThreadLocal<>();
    ContextRegistry.getInstance().registerThreadLocalAccessor(contextKey, requestId);
    try {
      Sinks.One<TokenInfo> idpResponse = Sinks.one();
      Mono<TokenInfo> sharedFetch =
          tokenCacheService.getOrCreateFetch(tokenKey, idpResponse.asMono()).publisher();
      Map<String, String> observedRequestIds = new ConcurrentHashMap<>();

      sharedFetch
          .doOnNext(ignored -> observedRequestIds.put("a", String.valueOf(requestId.get())))
          .contextWrite(reactor.util.context.Context.of(contextKey, "request-a"))
          .subscribe();
      sharedFetch
          .doOnNext(ignored -> observedRequestIds.put("b", String.valueOf(requestId.get())))
          .contextWrite(reactor.util.context.Context.of(contextKey, "request-b"))
          .subscribe();

      TokenInfo token = new TokenInfo();
      token.setAccessToken(SHARED_ACCESS_TOKEN);
      token.setExpiresIn(TOKEN_LIFETIME_SECONDS);
      idpResponse.tryEmitValue(token).orThrow();

      assertThat(observedRequestIds)
          .as("each attached waiter must observe its own ThreadLocals, not the triggering one's")
          .containsExactlyInAnyOrderEntriesOf(Map.of("a", "request-a", "b", "request-b"));
    } finally {
      ContextRegistry.getInstance().removeThreadLocalAccessor(contextKey);
      tokenCacheService.evictToken(tokenKey);
    }
  }

  @Test
  void backgroundRefreshStaysUnderTheRequestThatTriggeredIt() {
    firstTokenLifetimeSeconds = REFRESH_WINDOW_TOKEN_LIFETIME_SECONDS;
    releaseIdpResponse.complete(null);
    WebClient client = WebClient.create("http://127.0.0.1:" + localPort);
    String remoteApiUrl = "http://127.0.0.1:" + mockProvider.port();
    String tokenEndpoint = "http://127.0.0.1:" + mockIdp.port() + "/token";
    String jumperConfigBase64 = buildExternalOauthJumperConfig(remoteApiUrl, tokenEndpoint);
    String consumerToken = TokenUtil.getConsumerAccessToken();

    ResponseEntity<String> primingResponse =
        sendProxyRequest(
                client,
                "/req-a",
                remoteApiUrl,
                tokenEndpoint,
                jumperConfigBase64,
                consumerToken,
                TRACE_ID_A,
                SPAN_ID_A,
                TARDIS_TRACE_ID_A)
            .block(Duration.ofSeconds(5));
    assertThat(primingResponse).isNotNull();
    assertThat(primingResponse.getStatusCode().value()).isEqualTo(200);

    ResponseEntity<String> refreshTriggerResponse =
        sendProxyRequest(
                client,
                "/req-b",
                remoteApiUrl,
                tokenEndpoint,
                jumperConfigBase64,
                consumerToken,
                TRACE_ID_B,
                SPAN_ID_B,
                TARDIS_TRACE_ID_B)
            .block(Duration.ofSeconds(5));
    assertThat(refreshTriggerResponse).isNotNull();
    assertThat(refreshTriggerResponse.getStatusCode().value()).isEqualTo(200);

    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              assertThat(idpCallCount)
                  .as("request B should hit the cache and start exactly one background refresh")
                  .hasValue(2);
              SpanData incomingB = findIncomingSpan(TRACE_ID_B);
              assertThat(incomingB).isNotNull();
              assertThat(idpSpans())
                  .as("background refresh IdP span should be a child of request B's incoming span")
                  .anySatisfy(
                      span -> {
                        assertThat(span.getTraceId()).isEqualTo(TRACE_ID_B);
                        assertThat(span.getParentSpanId()).isEqualTo(incomingB.getSpanId());
                      });
            });
  }

  private Mono<ResponseEntity<String>> sendProxyRequest(
      WebClient client,
      String path,
      String remoteApiUrl,
      String tokenEndpoint,
      String jumperConfigBase64,
      String consumerToken,
      String b3TraceId,
      String b3SpanId,
      String tardisTraceId) {
    return client
        .get()
        .uri(Constants.PROXY_ROOT_PATH_PREFIX + path)
        .header(Constants.HEADER_JUMPER_CONFIG, jumperConfigBase64)
        .header(Constants.HEADER_AUTHORIZATION, "Bearer " + consumerToken)
        .header(Constants.HEADER_REMOTE_API_URL, remoteApiUrl)
        .header(Constants.HEADER_TOKEN_ENDPOINT, tokenEndpoint)
        .header(Constants.HEADER_API_BASE_PATH, "/")
        .header(Constants.HEADER_REALM, Constants.DEFAULT_REALM)
        .header(Constants.HEADER_X_TARDIS_TRACE_ID, tardisTraceId)
        .header(Constants.HEADER_X_B3_TRACE_ID, b3TraceId)
        .header(Constants.HEADER_X_B3_SPAN_ID, b3SpanId)
        .header(Constants.HEADER_X_B3_SAMPLED, "1")
        .retrieve()
        .toEntity(String.class);
  }

  private static String buildExternalOauthJumperConfig(String remoteApiUrl, String tokenEndpoint) {
    OauthCredentials credentials = new OauthCredentials();
    credentials.setGrantType("client_credentials");
    credentials.setClientId("coalesce-trace-client");
    credentials.setClientSecret("coalesce-trace-secret");

    HashMap<String, OauthCredentials> oauth = new HashMap<>();
    oauth.put(Constants.OAUTH_PROVIDER_KEY, credentials);

    JumperConfig jc = new JumperConfig();
    jc.setRemoteApiUrl(remoteApiUrl);
    jc.setExternalTokenEndpoint(tokenEndpoint);
    jc.setApiBasePath("/");
    jc.setRealmName(Constants.DEFAULT_REALM);
    jc.setOauth(oauth);
    return JumperConfig.toJsonBase64(jc);
  }

  private double activeWaiterCount() {
    Gauge gauge = meterRegistry.find("jumper.oauth.token.waiters").gauge();
    return gauge == null ? 0.0 : gauge.value();
  }

  private SpanData findIncomingSpan(String traceId) {
    return spanProcessor.endedSpans().stream()
        .filter(span -> "incoming request".equals(span.getName()))
        .filter(span -> traceId.equals(span.getTraceId()))
        .findFirst()
        .orElse(null);
  }

  private SpanData findProviderSpanByTardisTraceId(String tardisTraceId) {
    AttributeKey<String> tardisTraceKey =
        AttributeKey.stringKey(Constants.HEADER_X_TARDIS_TRACE_ID);
    return spanProcessor.endedSpans().stream()
        .filter(span -> "outgoing request: provider".equals(span.getName()))
        .filter(span -> tardisTraceId.equals(span.getAttributes().get(tardisTraceKey)))
        .findFirst()
        .orElse(null);
  }

  private SpanData findIdpSpan() {
    return idpSpans().stream().findFirst().orElse(null);
  }

  private List<SpanData> idpSpans() {
    return spanProcessor.endedSpans().stream()
        .filter(span -> "outgoing request: idp".equals(span.getName()))
        .toList();
  }

  private record CapturedProviderRequest(String b3TraceId, String b3SpanId, String authorization) {}

  @TestConfiguration(proxyBeanMethods = false)
  static class SpanRecorderConfiguration {

    @Bean
    RecordingSpanProcessor recordingSpanProcessor() {
      return new RecordingSpanProcessor();
    }
  }

  static class RecordingSpanProcessor implements SpanProcessor {

    private final List<SpanData> endedSpans = new CopyOnWriteArrayList<>();

    @Override
    public void onStart(Context parentContext, ReadWriteSpan span) {}

    @Override
    public boolean isStartRequired() {
      return false;
    }

    @Override
    public void onEnd(ReadableSpan span) {
      endedSpans.add(span.toSpanData());
    }

    @Override
    public boolean isEndRequired() {
      return true;
    }

    List<SpanData> endedSpans() {
      return List.copyOf(endedSpans);
    }

    void clear() {
      endedSpans.clear();
    }
  }
}
