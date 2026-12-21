// SPDX-FileCopyrightText: 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.keycard;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpMethod;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;

@Configuration(proxyBeanMethods = false)
@Profile("keycard")
@EnableConfigurationProperties(KeycardProperties.class)
class KeycardConfiguration {
  @Bean
  WebClient keycardWebClient() {
    // Only used to fetch the zone's public signing keys over verified HTTPS.
    return WebClient.builder().build();
  }

  @Bean
  RouterFunction<ServerResponse> keycardRoute(
      KeycardProperties config, @Qualifier("keycardWebClient") WebClient client) {
    var decoder =
        NimbusReactiveJwtDecoder.withJwkSetUri(config.jwks().toString())
            .webClient(client)
            .jwsAlgorithm(SignatureAlgorithm.RS256)
            .jwsAlgorithm(SignatureAlgorithm.ES256)
            .build();
    decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(config.issuer().toString()));
    var gateway = new KeycardGateway(config, decoder);
    return RouterFunctions.route(
        request ->
            request.method() == HttpMethod.GET
                && request.uri().getRawPath().equals(config.audience().getRawPath())
                && request.uri().getRawQuery() == null,
        gateway::handle);
  }
}
