package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Pure unit tests for {@link ConsolePrincipal#toString()} (PR #48 review, comment 9): Spring
 * Security's DEBUG line "Set SecurityContextHolder to ..." prints the authentication and its
 * principal, so neither may carry the email or the display name. Tests follow BDD naming
 * convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ConsolePrincipalTest {

  private static final Instant ISSUED_AT = Instant.parse("2026-12-07T10:00:00Z");
  private static final ConsolePrincipal PRINCIPAL =
      new ConsolePrincipal(
          "8f14e45f-ceea-4e7a-9d6b-1c2d3e4f5a6b",
          ISSUED_AT,
          "dev.person@example.com",
          true,
          "Dev Person");

  // ==================== PRINCIPAL ====================

  @Test
  void givenPrincipalWithEmailAndName_whenPrinted_thenOnlySubjectIssueTimeAndVerification() {
    // When
    String printed = PRINCIPAL.toString();

    // Then
    assertThat(printed)
        .isEqualTo(
            "ConsolePrincipal[subject=8f14e45f-ceea-4e7a-9d6b-1c2d3e4f5a6b,"
                + " issuedAt=2026-12-07T10:00:00Z, emailVerified=true]")
        .doesNotContain("dev.person", "example.com", "Dev Person");
  }

  // ==================== AUTHENTICATION ====================

  @Test
  void givenConsoleAuthentication_whenPrinted_thenNoEmailNameOrToken() {
    // Given: the authentication Spring Security's DEBUG log prints
    Jwt token =
        new Jwt(
            "header.payload.signature-value",
            ISSUED_AT,
            ISSUED_AT.plusSeconds(300),
            Map.of("alg", "RS256"),
            Map.of("sub", PRINCIPAL.subject(), "email", PRINCIPAL.email()));
    ConsoleAuthentication authentication = new ConsoleAuthentication(PRINCIPAL, token);

    // When
    String printed = authentication.toString();

    // Then
    assertThat(printed)
        .contains(PRINCIPAL.subject())
        .doesNotContain("dev.person", "Dev Person", "signature-value");
  }
}
