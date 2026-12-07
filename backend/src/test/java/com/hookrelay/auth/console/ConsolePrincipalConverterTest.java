package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * {@link ConsolePrincipalConverter} (step A.2 of {@code docs/AUTH_PLAN.md}, H.3): a validated
 * access token becomes an authenticated {@link ConsoleAuthentication} without authorities whose
 * email and display name fit their columns, and whose verified flag is never true without an email.
 */
class ConsolePrincipalConverterTest {

  private static final Instant ISSUED_AT = Instant.parse("2026-12-05T12:00:00Z");
  private static final String SUBJECT = "3f2c9b8e-6a5d-4c3b-9a1f-2e4d6c8b0a1e";

  private final ConsolePrincipalConverter converter = new ConsolePrincipalConverter();

  // ==================== PRINCIPAL TESTS ====================

  @Test
  void givenValidToken_whenConverted_thenAuthenticatedPrincipalWithoutAuthorities() {
    // Given
    Jwt jwt = jwt(claims -> {});

    // When
    ConsoleAuthentication authentication = (ConsoleAuthentication) converter.convert(jwt);

    // Then
    assertThat(authentication.isAuthenticated()).isTrue();
    assertThat(authentication.getAuthorities()).isEmpty();
    assertThat(authentication.getName()).isEqualTo(SUBJECT);
    assertThat(authentication.tokenValue()).isEqualTo("token");
    assertThat(authentication.getPrincipal())
        .isEqualTo(
            new ConsolePrincipal(SUBJECT, ISSUED_AT, "dev@example.com", true, "Dev Example"));
  }

  // ==================== EMAIL TESTS ====================

  @Test
  void givenEmailLongerThan320_whenConverted_thenEmailNullAndUnverified() {
    // Given: 321 characters, claimed verified
    String email = "a".repeat(321 - "@example.com".length()) + "@example.com";
    Jwt jwt = jwt(claims -> claims.email(email).emailVerified(true));

    // When
    ConsolePrincipal principal = principal(jwt);

    // Then
    assertThat(email).hasSize(321);
    assertThat(principal.email()).isNull();
    assertThat(principal.emailVerified()).isFalse();
  }

  @Test
  void givenEmailOf320WithSurroundingSpaces_whenConverted_thenTrimmedAndKept() {
    // Given
    String email = "a".repeat(320 - "@example.com".length()) + "@example.com";
    Jwt jwt = jwt(claims -> claims.email("  " + email + " ").emailVerified(true));

    // When
    ConsolePrincipal principal = principal(jwt);

    // Then
    assertThat(principal.email()).isEqualTo(email);
    assertThat(principal.emailVerified()).isTrue();
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"   "})
  void givenMissingOrBlankEmailClaimedVerified_whenConverted_thenEmailNullAndUnverified(
      String email) {
    // Given
    Jwt jwt = jwt(claims -> claims.email(email).emailVerified(true));

    // When
    ConsolePrincipal principal = principal(jwt);

    // Then
    assertThat(principal.email()).isNull();
    assertThat(principal.emailVerified()).isFalse();
  }

  @Test
  void givenEmailVerifiedClaimMissing_whenConverted_thenUnverified() {
    // Given
    Jwt jwt = jwt(claims -> claims.emailVerified(null));

    // When
    ConsolePrincipal principal = principal(jwt);

    // Then
    assertThat(principal.email()).isEqualTo("dev@example.com");
    assertThat(principal.emailVerified()).isFalse();
  }

  // ==================== DISPLAY NAME TESTS ====================

  static Stream<Arguments> namesWithControlCharacters() {
    return Stream.of(
        Arguments.of("Dev\u0000 Exa\u001Bmple\n", "Dev Example"),
        Arguments.of("\tDev\u007F Example\u0085", "Dev Example"),
        Arguments.of("\r\n Dév  Ëxample \u0000", "Dév  Ëxample"),
        // format, private-use and unassigned code points (PR #48 review, comment 19)
        Arguments.of("Dev \u202Eelpmaxe\u202C", "Dev elpmaxe"),
        Arguments.of("\u2066Dev\u2069 Ex\u200Bample\uFEFF", "Dev Example"),
        Arguments.of("Dev\uE000 Example\u0378", "Dev Example"),
        Arguments.of("Dev 😀 Example", "Dev 😀 Example"));
  }

  @ParameterizedTest
  @MethodSource("namesWithControlCharacters")
  void givenNameWithControlCharacters_whenConverted_thenCharactersRemoved(
      String name, String expected) {
    // Given
    Jwt jwt = jwt(claims -> claims.name(name));

    // When
    ConsolePrincipal principal = principal(jwt);

    // Then
    assertThat(principal.displayName()).isEqualTo(expected);
  }

  @Test
  void givenNameLongerThan120CodePoints_whenConverted_thenCutTo120CodePoints() {
    // Given: 121 supplementary characters (two UTF-16 units each)
    String name = "😀".repeat(121);
    Jwt jwt = jwt(claims -> claims.name(name));

    // When
    String displayName = principal(jwt).displayName();

    // Then: cut between code points, never inside a surrogate pair
    assertThat(displayName.codePointCount(0, displayName.length())).isEqualTo(120);
    assertThat(displayName).isEqualTo("😀".repeat(120));
  }

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {"   ", "\u0007\u0008", " \n\t "})
  void givenBlankOrControlOnlyName_whenConverted_thenDisplayNameNull(String name) {
    // Given
    Jwt jwt = jwt(claims -> claims.name(name));

    // When
    ConsolePrincipal principal = principal(jwt);

    // Then
    assertThat(principal.displayName()).isNull();
  }

  // ==================== HELPERS ====================

  private ConsolePrincipal principal(Jwt jwt) {
    return ((ConsoleAuthentication) converter.convert(jwt)).getPrincipal();
  }

  private static Jwt jwt(Consumer<Claims> customizer) {
    Claims claims = new Claims();
    customizer.accept(claims);
    Jwt.Builder builder =
        Jwt.withTokenValue("token")
            .header("alg", "RS256")
            .subject(SUBJECT)
            .issuedAt(ISSUED_AT)
            .expiresAt(ISSUED_AT.plusSeconds(300));
    if (claims.email != null) {
      builder.claim("email", claims.email);
    }
    if (claims.emailVerified != null) {
      builder.claim("email_verified", claims.emailVerified);
    }
    if (claims.name != null) {
      builder.claim("name", claims.name);
    }
    return builder.build();
  }

  /** The claims a test changes; null leaves a claim out. */
  private static final class Claims {
    private String email = "dev@example.com";
    private Boolean emailVerified = Boolean.TRUE;
    private String name = "Dev Example";

    Claims email(String value) {
      this.email = value;
      return this;
    }

    Claims emailVerified(Boolean value) {
      this.emailVerified = value;
      return this;
    }

    Claims name(String value) {
      this.name = value;
      return this;
    }
  }
}
