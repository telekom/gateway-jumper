// SPDX-FileCopyrightText: 2024 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package jumper.service;

import io.jsonwebtoken.*;
import java.security.Key;
import java.security.interfaces.RSAKey;
import java.util.*;
import jumper.Constants;
import jumper.model.config.JumperConfig;
import jumper.model.config.JumperConfig.ConfiguredClaim;
import jumper.model.config.KeyInfo;
import jumper.util.OauthTokenUtil;
import jumper.util.RsaUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@Slf4j
public class TokenGeneratorService {

  private final KeyInfoService keyInfoService;

  // The Keycard-only gateway never mints local tokens or mounts a signing key.
  public TokenGeneratorService(@Lazy KeyInfoService keyInfoService) {
    this.keyInfoService = keyInfoService;
  }

  private String fromRealm(Claims claims, String issuer, Date expiration, Date issuedAt) {
    log.debug("GatewayToken or OneToken: Loading keyInfo");
    KeyInfo keyInfo = keyInfoService.getKeyInfo();
    return generateToken(claims, issuer, expiration, issuedAt, keyInfo);
  }

  private String fromKey(Claims claims, String issuer, Date expiration, Date issuedAt, String key) {

    KeyInfo keyInfo = new KeyInfo();
    try {
      keyInfo.setPk(RsaUtils.getPrivateKey(key));
    } catch (Exception e) {
      throw new ResponseStatusException(
          HttpStatus.UNAUTHORIZED, "Invalid key configuration: " + e.getMessage());
    }

    return generateToken(claims, issuer, expiration, issuedAt, keyInfo);
  }

  public String createJwtTokenFromKey(
      Claims claims, String issuer, Date expiration, Date issuedAt, String key) {
    return fromKey(claims, issuer, expiration, issuedAt, key);
  }

  private String generateToken(
      Claims claims, String issuer, Date expiration, Date issuedAt, KeyInfo key) {
    // Enforce RFC 7518 (Section 3.3) up front: RS256 requires RSA keys >= 2048 bits. jjwt surfaces
    // a too-weak key as a SignatureException at signing time; checking here keeps the 401 mapping
    // explicit and independent of jjwt's internal exception type.
    assertKeyStrongEnoughForRs256(key.getPk());

    JwtBuilder builder =
        Jwts.builder()
            .claims(claims)
            .issuer(issuer)
            .expiration(expiration)
            .issuedAt(issuedAt)
            .signWith(key.getPk(), Jwts.SIG.RS256);

    // Preserve the historical header shape: {"typ":"JWT","alg":"RS256"} (+ "kid" when present).
    // A null kid (e.g. the external-IDP client assertion signed via fromKey) must be omitted.
    var header = builder.header().add("typ", "JWT");
    if (Objects.nonNull(key.getKid())) {
      header.keyId(key.getKid());
    }

    return header.and().compact();
  }

  private static void assertKeyStrongEnoughForRs256(Key key) {
    if (key instanceof RSAKey rsaKey && rsaKey.getModulus().bitLength() < 2048) {
      throw new ResponseStatusException(
          HttpStatus.UNAUTHORIZED,
          "Key is too weak: The JWT JWA Specification (RFC 7518, Section 3.3) states that keys used"
              + " with RS256 MUST have a size >= 2048 bits.");
    }
  }

  public String generateEnhancedLastMileGatewayToken(
      JumperConfig jc, String operation, String issuer, String publisherId, String subscriberId) {

    String configuredAudience = resolveConfiguredAudience(jc);

    Jwt<?, Claims> authorizationTokenClaims =
        OauthTokenUtil.getAllClaimsFromToken(jc.getAuthorizationToken());

    Date issuedAt = authorizationTokenClaims.getPayload().getIssuedAt();
    Date expiration = authorizationTokenClaims.getPayload().getExpiration();
    String sub = authorizationTokenClaims.getPayload().get(Constants.TOKEN_CLAIM_SUB, String.class);
    Set<String> audiences = authorizationTokenClaims.getPayload().getAudience();

    ClaimsBuilder claims =
        Jwts.claims()
            .add(Constants.TOKEN_CLAIM_TYP, "Bearer")
            .add(Constants.TOKEN_CLAIM_AZP, "stargate")
            .subject(sub)
            .add(Constants.TOKEN_CLAIM_OPERATION, operation)
            .add(Constants.TOKEN_CLAIM_CLIENT_ID, jc.getConsumer())
            .add(Constants.TOKEN_CLAIM_ORIGIN_ZONE, jc.getConsumerOriginZone())
            .add(Constants.TOKEN_CLAIM_ORIGIN_STARGATE, jc.getConsumerOriginStargate());

    if (Objects.nonNull(jc.getRequestPath())) {
      claims.add(Constants.TOKEN_CLAIM_REQUEST_PATH, jc.getRequestPath());
    }

    if (Objects.nonNull(jc.getEnvName())) {
      claims.add(Constants.TOKEN_CLAIM_ACCESS_TOKEN_ENVIRONMENT, jc.getEnvName());
    }

    if (Objects.nonNull(jc.getSecurityScopes())) {
      claims.add(Constants.TOKEN_CLAIM_SCOPE, jc.getSecurityScopes());
    }

    if (Objects.nonNull(publisherId)) {
      claims.add(Constants.TOKEN_CLAIM_ACCESS_TOKEN_PUBLISHER_ID, publisherId);
    }

    if (Objects.nonNull(subscriberId)) {
      claims.add(Constants.TOKEN_CLAIM_ACCESS_TOKEN_SUBSCRIBER_ID, subscriberId);
    }

    // A lone audience uses .single(...) rather than .add(...): jjwt only collapses the aud claim
    // to a plain JSON string (matching pre-migration wire format) via .single(...); .add(...)
    // always emits a JSON array, even when adding just one element.
    // Provider audience precedence: configured audience, incoming token audiences, then the
    // subscriberId fallback used by pub/sub calls.
    if (Objects.nonNull(configuredAudience)) {
      claims.audience().single(configuredAudience);
    } else if (Objects.nonNull(audiences) && !audiences.isEmpty()) {
      if (audiences.size() == 1) {
        claims.audience().single(audiences.iterator().next());
      } else {
        claims.audience().add(audiences).and();
      }
    } else if (Objects.nonNull(subscriberId)) {
      claims.audience().single(subscriberId);
    }

    return fromRealm(claims.build(), issuer, expiration, issuedAt);
  }

  /**
   * Generates a provider-facing LMS token with {@code azp: "stargate"}.
   *
   * <p>Used on real routes to replace the consumer's Iris token before forwarding to the upstream
   * API.
   */
  public String generateProviderLmsToken(
      JumperConfig jc, String operation, String issuer, String publisherId, String subscriberId) {
    return generateEnhancedLastMileGatewayToken(jc, operation, issuer, publisherId, subscriberId);
  }

  /**
   * Resolves the provider-configured {@code aud} claim, if any.
   *
   * <p>Returns {@code null} when the provider configured no audience, in which case the incoming
   * token's audiences and then the pub/sub {@code subscriberId} act as fallbacks.
   *
   * <p>{@code valueFrom: ConsumerClientId} resolves from {@link JumperConfig#getConsumer()}, which
   * is derived from the incoming {@code Authorization} token. This is the original consumer's
   * client id on every path, including the provider-side hop of a mesh call, where Kong restores
   * the forwarded {@code consumer-token} into {@code Authorization} before invoking Jumper.
   */
  private static String resolveConfiguredAudience(JumperConfig jc) {
    Optional<ConfiguredClaim> configuredClaim = jc.getConfiguredAudienceClaim();
    if (configuredClaim.isEmpty()) {
      return null;
    }

    ConfiguredClaim claim = configuredClaim.get();
    boolean hasValue = Objects.nonNull(claim.getValue());
    boolean hasValueFrom = Objects.nonNull(claim.getValueFrom());
    if (hasValue == hasValueFrom) {
      throw invalidAudienceConfiguration("exactly one of value or valueFrom must be set");
    }
    if (hasValue) {
      if (StringUtils.isBlank(claim.getValue())) {
        throw invalidAudienceConfiguration("value must not be blank");
      }
      return claim.getValue();
    }
    if (!Constants.CLAIM_VALUE_FROM_CONSUMER_CLIENT_ID.equals(claim.getValueFrom())) {
      throw invalidAudienceConfiguration("unsupported valueFrom");
    }
    if (StringUtils.isBlank(jc.getConsumer())) {
      throw invalidAudienceConfiguration("ConsumerClientId could not be resolved");
    }
    return jc.getConsumer();
  }

  private static ResponseStatusException invalidAudienceConfiguration(String reason) {
    log.error("Invalid aud claim configuration: {}", reason);
    return new ResponseStatusException(
        HttpStatus.INTERNAL_SERVER_ERROR, "Invalid aud claim configuration: " + reason);
  }

  public String generateGatewayTokenForPublisher(String issuer, String realm) {
    Claims claims =
        Jwts.claims()
            .add(Constants.TOKEN_CLAIM_TYP, "Bearer")
            .add(Constants.TOKEN_CLAIM_AZP, "stargate")
            .add(Constants.TOKEN_CLAIM_CLIENT_ID, "gateway")
            .build();

    return fromRealm(
        claims,
        issuer,
        new Date(System.currentTimeMillis() + 300 * 1000),
        new Date(System.currentTimeMillis()));
  }
}
