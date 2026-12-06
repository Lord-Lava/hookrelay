package com.hookrelay.auth.console;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;

/**
 * The caller of a console request as its validated access token states it (step A.2 of {@code
 * docs/AUTH_PLAN.md}); built by {@link ConsolePrincipalConverter}. It carries no token material, so
 * printing it can never leak a credential.
 *
 * @param subject the Keycloak subject ({@code sub}), 1 to 255 characters
 * @param issuedAt the token's {@code iat}, the watermark of the claims below
 * @param email the trimmed {@code email} claim of at most 320 characters, or null
 * @param emailVerified the {@code email_verified} claim; false when {@code email} is null
 * @param displayName the {@code name} claim without control characters, at most 120 characters, or
 *     null
 */
public record ConsolePrincipal(
    String subject, Instant issuedAt, String email, boolean emailVerified, String displayName)
    implements Serializable {

  public ConsolePrincipal {
    Objects.requireNonNull(subject, "subject");
    Objects.requireNonNull(issuedAt, "issuedAt");
    emailVerified = emailVerified && email != null;
  }
}
