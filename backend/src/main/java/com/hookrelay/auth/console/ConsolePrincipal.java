package com.hookrelay.auth.console;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;

/**
 * The caller of a console request as its validated access token states it (step A.2 of {@code
 * docs/AUTH_PLAN.md}); built by {@link ConsolePrincipalConverter}. It carries no token material, so
 * printing it can never leak a credential, and {@link #toString()} leaves out the email and the
 * display name (personal data, AGENTS.md 7.5): Spring Security's DEBUG log prints the
 * authentication, and with it this principal, on every request.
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

  /** The subject, the issue time and the verification flag only; never the email or the name. */
  @Override
  public String toString() {
    return "ConsolePrincipal[subject="
        + subject
        + ", issuedAt="
        + issuedAt
        + ", emailVerified="
        + emailVerified
        + "]";
  }
}
