package com.hookrelay.auth.console;

import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.ConsoleProperties.Oidc;
import com.nimbusds.jose.jwk.source.JWKSetBasedJWKSource;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.DefaultResourceRetriever;
import com.nimbusds.jose.util.Resource;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.BadJWTException;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.Proxy;
import java.net.URL;
import java.time.Clock;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtClaimValidator;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtIssuerValidator;
import org.springframework.security.oauth2.jwt.JwtTimestampValidator;
import org.springframework.security.oauth2.jwt.JwtTypeValidator;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/**
 * Builds the console's {@link JwtDecoder} and its JWKS source (step A.2 of {@code
 * docs/AUTH_PLAN.md}, H.2; ADR-029).
 *
 * <p>Keys. Nimbus {@link JWKSourceBuilder} (nimbus-jose-jwt 10.9.1, the version Spring Security
 * 7.1.2 resolves; method names and millisecond units checked in its source): a cache of {@code
 * jwks-cache-ttl}, refresh-ahead off (no background executor: the only fetches are the ones a
 * request triggers), rate limiting with {@code jwks-min-refetch-interval} (at most two fetches per
 * interval, so an unknown-{@code kid} flood costs two fetches), outage tolerance of {@code
 * jwks-outage-tolerance} (the last good set keeps validating while the endpoint fails), no retry.
 * Fetches use the JDK's {@code HttpURLConnection} through {@link DefaultResourceRetriever} with the
 * configured timeouts, a 64 KiB size limit, no proxy and no redirect; every failed fetch counts
 * {@code hookrelay.console.jwks_fetch_failures}. The first fetch and the fetch after the cache TTL
 * run on the request thread inside the security filter chain, before any controller and outside any
 * database transaction; the refetch for an unknown {@code kid} runs off it, and the request waits
 * for it at most {@code jwks-unknown-kid-wait} ({@link BoundedUnknownKidJwkSource}, R9.1-D3).
 *
 * <p>Tokens. Only RS256 ({@code none}, HMAC and key-confusion tokens fail signature selection), a
 * raw {@code iat} claim ({@link #requireIssueTime}), and the claims of {@link #validator}: lifetime
 * with {@code clock-skew} ({@code exp} required), the exact issuer, the audience, the authorized
 * party, {@code typ} {@code Bearer} (Keycloak's ID and refresh tokens carry {@code ID} and {@code
 * Refresh}), a non-null {@code iat} and a subject of 1 to 255 characters. Nothing here logs a
 * token.
 */
public class ConsoleJwtDecoderFactory {

  /** Largest JWKS document accepted, in bytes. */
  static final int JWKS_SIZE_LIMIT = 64 * 1024;

  /** Longest accepted subject ({@code users.subject}). */
  static final int MAX_SUBJECT_LENGTH = 255;

  private static final Logger LOG = LoggerFactory.getLogger(ConsoleJwtDecoderFactory.class);

  private final Oidc oidc;
  private final ConsoleRequestMetrics metrics;

  public ConsoleJwtDecoderFactory(ConsoleProperties properties, ConsoleRequestMetrics metrics) {
    this.oidc = properties.oidc();
    this.metrics = metrics;
  }

  /** A new decoder with its own key cache; the console chain builds one. */
  public JwtDecoder create() {
    JWKSource<SecurityContext> built =
        JWKSourceBuilder.<SecurityContext>create(jwksUrl(oidc), new JwksRetriever(oidc, metrics))
            .cache(oidc.jwksCacheTtl().toMillis(), oidc.jwksReadTimeout().toMillis())
            .refreshAheadCache(false)
            .rateLimited(oidc.jwksMinRefetchInterval().toMillis())
            .outageTolerant(oidc.jwksOutageTolerance().toMillis())
            .retrying(false)
            .build();
    JWKSource<SecurityContext> keys =
        new BoundedUnknownKidJwkSource(
            keySetSource(built), oidc.jwksUnknownKidWait(), metrics::jwksUnknownKidWaitExpired);
    NimbusJwtDecoder decoder =
        NimbusJwtDecoder.withJwkSource(keys)
            .jwsAlgorithm(SignatureAlgorithm.RS256)
            .jwtProcessorCustomizer(processor ->
                processor.setJWTClaimsSetVerifier(ConsoleJwtDecoderFactory::requireIssueTime))
            .build();
    decoder.setJwtValidator(validator(oidc, Clock.systemUTC()));
    return decoder;
  }

  /**
   * The claim checks of every console token. Each failed check reports an OAuth 2.0 {@code
   * invalid_token} error whose description names the claim, never its value. The predicates take
   * the raw claim value, so a claim of an unexpected JSON type ({@code azp} as an array, a numeric
   * {@code sub}) is a rejection, never a {@code ClassCastException}.
   *
   * <p>Built with {@link JwtValidators#createDefaultWithValidators}, so Spring Security's defaults
   * that the console's own checks do not replace stay in place (PR #48 review, comment 20): the
   * {@code typ} header check ({@link JwtTypeValidator#jwt()}: {@code JWT} or absent, as Keycloak's
   * access tokens carry) and the X.509 certificate binding of a {@code cnf} claim, which refuses a
   * certificate-bound token without its client certificate. The console's lifetime check, with its
   * configured skew and a required {@code exp}, replaces the default one.
   */
  public static OAuth2TokenValidator<Jwt> validator(Oidc oidc, Clock clock) {
    JwtTimestampValidator lifetime = new JwtTimestampValidator(oidc.clockSkew());
    lifetime.setAllowEmptyExpiryClaim(false);
    lifetime.setClock(clock);
    String audience = oidc.audience();
    String authorizedParty = oidc.authorizedParty();
    return JwtValidators.createDefaultWithValidators(
        List.<OAuth2TokenValidator<Jwt>>of(
            lifetime,
            new JwtIssuerValidator(Objects.requireNonNull(oidc.issuer(), "issuer")),
            new JwtClaimValidator<Object>(
                JwtClaimNames.AUD,
                values ->
                    values instanceof Collection<?> collection && collection.contains(audience)),
            new JwtClaimValidator<Object>("azp", authorizedParty::equals),
            new JwtClaimValidator<Object>("typ", "Bearer"::equals),
            new JwtClaimValidator<Object>(JwtClaimNames.IAT, Objects::nonNull),
            new JwtClaimValidator<Object>(
                JwtClaimNames.SUB,
                subject ->
                    subject instanceof String text
                        && !text.isBlank()
                        && text.length() <= MAX_SUBJECT_LENGTH)));
  }

  /**
   * Refuses a token without {@code iat} before Spring Security converts its claims: {@code
   * MappedJwtClaimSetConverter} (7.1.2) fills a missing {@code iat} with {@code exp} minus one
   * second, which would defeat the {@code iat} validator below and push the provisioning watermark
   * ahead of the token's real issue time.
   */
  static void requireIssueTime(JWTClaimsSet claims, SecurityContext context)
      throws BadJWTException {
    if (claims.getIssueTime() == null) {
      throw new BadJWTException("JWT iat claim is missing");
    }
  }

  /**
   * The caching chain inside the builder's {@link JWKSetBasedJWKSource}: without a failover source,
   * {@code JWKSourceBuilder.build()} (nimbus-jose-jwt 10.9.1) wraps its outermost {@link
   * JWKSetSource} in one.
   */
  private static JWKSetSource<SecurityContext> keySetSource(JWKSource<SecurityContext> built) {
    if (built instanceof JWKSetBasedJWKSource<SecurityContext> setBased) {
      return setBased.getJWKSetSource();
    }
    throw new IllegalStateException(
        "JWKSourceBuilder built an unexpected " + built.getClass().getSimpleName());
  }

  private static URL jwksUrl(Oidc oidc) {
    try {
      return Objects.requireNonNull(oidc.jwksLocation(), "jwks-uri").toURL();
    } catch (MalformedURLException invalid) {
      throw new IllegalArgumentException(
          "hookrelay.console.oidc.jwks-uri must be an absolute http:// or https:// URI", invalid);
    }
  }

  /**
   * {@link DefaultResourceRetriever} with the configured timeouts and size limit, without a proxy
   * and without following redirects, that counts failed fetches. The failure is logged by class
   * only: its message can carry the URL.
   */
  private static final class JwksRetriever extends DefaultResourceRetriever {

    private final ConsoleRequestMetrics metrics;

    JwksRetriever(Oidc oidc, ConsoleRequestMetrics metrics) {
      super(
          Math.toIntExact(oidc.jwksConnectTimeout().toMillis()),
          Math.toIntExact(oidc.jwksReadTimeout().toMillis()),
          JWKS_SIZE_LIMIT);
      this.metrics = metrics;
      setProxy(Proxy.NO_PROXY);
    }

    @Override
    protected HttpURLConnection openHTTPConnection(URL url) throws IOException {
      HttpURLConnection connection = super.openHTTPConnection(url);
      connection.setInstanceFollowRedirects(false);
      return connection;
    }

    @Override
    public Resource retrieveResource(URL url) throws IOException {
      try {
        return super.retrieveResource(url);
      } catch (IOException failure) {
        metrics.jwksFetchFailed();
        LOG.warn("JWKS fetch failed: {}", failure.getClass().getSimpleName());
        throw failure;
      }
    }
  }
}
