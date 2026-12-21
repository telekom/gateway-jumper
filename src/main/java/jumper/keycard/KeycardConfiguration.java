// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import java.util.List;
import java.util.function.BiFunction;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;

@Configuration(proxyBeanMethods = false)
@Profile("keycard")
@EnableConfigurationProperties(KeycardProperties.class)
class KeycardConfiguration {
  @Bean
  WebClient keycardWebClient() {
    // Dedicated HTTPS client: no shared bearer defaults, redirects or legacy TLS overrides.
    return WebClient.builder()
        .clientConnector(
            new ReactorClientHttpConnector(
                HttpClient.create().disableRetry(true).followRedirect(false)))
        .codecs(c -> c.defaultCodecs().maxInMemorySize(65536))
        .build();
  }

  @Bean
  ReactiveJwtDecoder keycardDecoder(
      KeycardProperties config, @Qualifier("keycardWebClient") WebClient client) {
    var decoder =
        NimbusReactiveJwtDecoder.withJwkSetUri(config.jwks().toString())
            .webClient(client)
            .jwsAlgorithm(SignatureAlgorithm.RS256)
            .jwsAlgorithm(SignatureAlgorithm.ES256)
            .build();
    decoder.setJwtValidator(
        JwtValidators.createDefaultWithValidators(
            List.of(
                new JwtIssuerValidator(config.issuer().toString()),
                new JwtTypeValidator("at+jwt"))));
    return decoder;
  }

  @Bean
  @ConditionalOnProperty(name = "jumper.keycard.role", havingValue = "gateway")
  RouterFunction<ServerResponse> keycardRoute(
      KeycardProperties config,
      ReactiveJwtDecoder decoder,
      @Qualifier("keycardWebClient") WebClient client,
      @Value("${jumper.keycard.client-id}") String clientId,
      @Value("${jumper.keycard.client-secret}") String clientSecret) {
    var exchange = new KeycardExchange(config, client, decoder, clientId, clientSecret);
    return route(config, decoder, exchange::forward);
  }

  @Bean
  @ConditionalOnProperty(name = "jumper.keycard.role", havingValue = "echo")
  RouterFunction<ServerResponse> echoRoute(KeycardProperties config, ReactiveJwtDecoder decoder) {
    return route(config, decoder, (token, requestLog) -> KeycardGateway.echo(token));
  }

  private RouterFunction<ServerResponse> route(
      KeycardProperties config,
      ReactiveJwtDecoder decoder,
      BiFunction<Jwt, KeycardRequestLog, Mono<ServerResponse>> handler) {
    var gateway = new KeycardGateway(config, decoder, handler);
    var resource =
        config.role() == KeycardProperties.Role.ECHO ? config.expectedTarget() : config.audience();
    return RouterFunctions.route(
        request ->
            request.method() == HttpMethod.GET
                && request.uri().getRawPath().equals(resource.getRawPath())
                && request.uri().getRawQuery() == null,
        gateway::handle);
  }
}
