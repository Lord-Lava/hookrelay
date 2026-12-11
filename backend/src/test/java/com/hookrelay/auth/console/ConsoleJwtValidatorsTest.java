package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.console.ConsoleProperties.Oidc;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.proc.BadJWTException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * The claim checks of console access tokens ({@link ConsoleJwtDecoderFactory#validator}, step A.2
 * of {@code docs/AUTH_PLAN.md}, H.2), on Keycloak-shaped claim sets with a fixed clock. Each broken
 * claim is rejected as {@code invalid_token} by the check of that claim; signature and algorithm
 * checks are covered over HTTP by {@code ConsoleAuthenticationHttpIntegrationTest}.
 */
class ConsoleJwtValidatorsTest {

  private static final Instant NOW = Instant.parse("2026-12-05T12:00:00Z");
  private static final String ISSUER = "https://auth.example.com/realms/hookrelay";
  private static final Oidc OIDC =
      new Oidc(
          ISSUER,
          "http://keycloak:8080/realms/hookrelay/protocol/openid-connect/certs",
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null);

  private final OAuth2TokenValidator<Jwt> validator =
      ConsoleJwtDecoderFactory.validator(OIDC, Clock.fixed(NOW, ZoneOffset.UTC));

  // ==================== REJECTION TESTS ====================

  static Stream<Arguments> brokenClaims() {
    return Stream.of(
        broken("expired beyond skew", claims -> expire(claims, NOW.minusSeconds(31)), "expired"),
        broken("exp missing", claims -> claims.remove("exp"), "exp is required"),
        broken("not yet valid", claims -> claims.put("nbf", NOW.plusSeconds(31)), "used before"),
        broken("other issuer", claims -> claims.put("iss", ISSUER + "x"), "iss"),
        broken("issuer missing", claims -> claims.remove("iss"), "iss"),
        broken("account audience only", claims -> claims.put("aud", List.of("account")), "aud"),
        broken("audience missing", claims -> claims.remove("aud"), "aud"),
        broken("other client", claims -> claims.put("azp", "other-client"), "azp"),
        broken("azp array", claims -> claims.put("azp", List.of("hookrelay-dashboard")), "azp"),
        broken("azp missing", claims -> claims.remove("azp"), "azp"),
        broken("id token", claims -> claims.put("typ", "ID"), "typ"),
        broken("refresh token", claims -> claims.put("typ", "Refresh"), "typ"),
        broken("typ missing", claims -> claims.remove("typ"), "typ"),
        broken("iat missing", claims -> claims.remove("iat"), "iat"),
        broken("blank subject", claims -> claims.put("sub", " "), "sub"),
        broken("subject too long", claims -> claims.put("sub", "s".repeat(256)), "sub"),
        broken("numeric subject", claims -> claims.put("sub", 42), "sub"),
        broken("subject missing", claims -> claims.remove("sub"), "sub"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("brokenClaims")
  void givenTokenWithBrokenClaim_whenValidated_thenRejectedWithThatValidator(
      String name, Consumer<Map<String, Object>> breakIt, String expectedDescription) {
    // Given
    Map<String, Object> claims = keycloakClaims();
    breakIt.accept(claims);

    // When
    OAuth2TokenValidatorResult result = validator.validate(jwt(claims));

    // Then: exactly one check fails, as invalid_token, and it names the broken claim
    assertThat(result.hasErrors()).as(name).isTrue();
    assertThat(result.getErrors()).hasSize(1);
    OAuth2Error error = result.getErrors().iterator().next();
    assertThat(error.getErrorCode()).isEqualTo(OAuth2ErrorCodes.INVALID_TOKEN);
    assertThat(error.getDescription()).contains(expectedDescription);
  }

  @ParameterizedTest(name = "typ header {0}")
  @ValueSource(strings = {"logout+jwt", "at+jwt", "JWS", "jwt+refresh"})
  void givenTokenWithOtherTypeHeader_whenValidated_thenRejected(String type) {
    // Given: a token whose typ header is not JWT (PR #48 review, comment 20)
    Jwt jwt = jwt(keycloakClaims(), Map.of("typ", type));

    // When
    OAuth2TokenValidatorResult result = validator.validate(jwt);

    // Then
    assertThat(result.getErrors())
        .extracting(OAuth2Error::getErrorCode)
        .contains(OAuth2ErrorCodes.INVALID_TOKEN);
  }

  @Test
  void givenCertificateBoundToken_whenValidatedWithoutClientCertificate_thenRejected() {
    // Given: a cnf claim binding the token to a client certificate this request does not carry
    Map<String, Object> claims = keycloakClaims();
    claims.put("cnf", Map.of("x5t#S256", "bwcK0esc3ACC3DB2Y5_lESsXE8o9ltc05O89jdN-dg2"));

    // When
    OAuth2TokenValidatorResult result = validator.validate(jwt(claims));

    // Then
    assertThat(result.hasErrors()).isTrue();
  }

  // ==================== ACCEPTANCE TESTS ====================

  @Test
  void givenTokenWithoutTypeHeader_whenValidated_thenAccepted() {
    // Given: typ is optional in the JOSE header
    Jwt jwt = jwt(keycloakClaims(), Map.of());

    // When
    OAuth2TokenValidatorResult result = validator.validate(jwt);

    // Then
    assertThat(result.getErrors()).isEmpty();
  }

  @Test
  void givenValidKeycloakShapedToken_whenValidated_thenAccepted() {
    // Given
    Jwt jwt = jwt(keycloakClaims());

    // When
    OAuth2TokenValidatorResult result = validator.validate(jwt);

    // Then
    assertThat(result.getErrors()).isEmpty();
  }

  static Stream<Arguments> boundaryClaims() {
    return Stream.of(
        Arguments.of("expired exactly at the skew", "exp", NOW.minusSeconds(30)),
        Arguments.of("not before exactly at the skew", "nbf", NOW.plusSeconds(30)),
        Arguments.of("subject of 255 characters", "sub", "s".repeat(255)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("boundaryClaims")
  void givenClaimAtItsLimit_whenValidated_thenAccepted(String name, String claim, Object value) {
    // Given
    Map<String, Object> claims = keycloakClaims();
    claims.put("iat", NOW.minus(Duration.ofMinutes(10)));
    claims.put(claim, value);

    // When
    OAuth2TokenValidatorResult result = validator.validate(jwt(claims));

    // Then
    assertThat(result.getErrors()).as(name).isEmpty();
  }

  // ==================== RAW IAT TESTS ====================

  @Test
  void givenClaimsWithoutIssueTime_whenVerifiedBeforeConversion_thenBadJwtException() {
    // Given: Nimbus claims as signed, without iat
    JWTClaimsSet claims =
        new JWTClaimsSet.Builder().subject("subject").expirationTime(Date.from(NOW)).build();

    // When / Then: refused before MappedJwtClaimSetConverter could synthesize one
    assertThatThrownBy(() -> ConsoleJwtDecoderFactory.requireIssueTime(claims, null))
        .isInstanceOf(BadJWTException.class)
        .hasMessage("JWT iat claim is missing");
  }

  @Test
  void givenClaimsWithIssueTime_whenVerifiedBeforeConversion_thenAccepted() {
    // Given
    JWTClaimsSet claims =
        new JWTClaimsSet.Builder().subject("subject").issueTime(Date.from(NOW)).build();

    // When / Then
    assertThatCode(() -> ConsoleJwtDecoderFactory.requireIssueTime(claims, null))
        .doesNotThrowAnyException();
  }

  // ==================== HELPERS ====================

  /** An access token issued ten minutes ago that expired at {@code expiresAt}. */
  private static void expire(Map<String, Object> claims, Instant expiresAt) {
    claims.put("iat", NOW.minus(Duration.ofMinutes(10)));
    claims.put("exp", expiresAt);
  }

  private static Arguments broken(
      String name, Consumer<Map<String, Object>> breakIt, String expectedDescription) {
    return Arguments.of(name, breakIt, expectedDescription);
  }

  /** The claims of a Keycloak 26 access token of the dashboard client for the API audience. */
  private static Map<String, Object> keycloakClaims() {
    Map<String, Object> claims = new LinkedHashMap<>();
    claims.put("exp", NOW.plus(Duration.ofMinutes(5)));
    claims.put("iat", NOW.minusSeconds(10));
    claims.put("jti", "onrtac:7f1c2a3e-1111-4c5d-9e8f-0a1b2c3d4e5f");
    claims.put("iss", ISSUER);
    claims.put("aud", List.of("hookrelay-api", "account"));
    claims.put("sub", "3f2c9b8e-6a5d-4c3b-9a1f-2e4d6c8b0a1e");
    claims.put("typ", "Bearer");
    claims.put("azp", "hookrelay-dashboard");
    claims.put("sid", "5d4c3b2a-1f0e-4d9c-8b7a-6f5e4d3c2b1a");
    claims.put("scope", "openid email profile");
    claims.put("email_verified", true);
    claims.put("name", "Dev Example");
    claims.put("preferred_username", "dev@example.com");
    claims.put("email", "dev@example.com");
    return claims;
  }

  /** A Keycloak-shaped token: its JOSE header carries {@code typ: JWT}, as Keycloak's does. */
  private static Jwt jwt(Map<String, Object> claims) {
    return jwt(claims, Map.of("typ", "JWT"));
  }

  private static Jwt jwt(Map<String, Object> claims, Map<String, Object> extraHeaders) {
    return Jwt.withTokenValue("token")
        .header("alg", "RS256")
        .header("kid", "signing-key")
        .headers(headers -> headers.putAll(extraHeaders))
        .claims(values -> values.putAll(claims))
        .build();
  }
}
