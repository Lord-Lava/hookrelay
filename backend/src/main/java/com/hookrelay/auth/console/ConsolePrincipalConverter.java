package com.hookrelay.auth.console;

import com.hookrelay.common.DisplayText;
import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * Turns a validated Keycloak access token into a {@link ConsoleAuthentication} without authorities
 * (step A.2 of {@code docs/AUTH_PLAN.md}, H.3). The email is trimmed; one longer than {@value
 * #MAX_EMAIL_LENGTH} characters is dropped and then counts as unverified. The display name is the
 * {@code name} claim with every character a displayed name may not hold removed ({@link
 * DisplayText}: control, format, private-use and unassigned code points), cut to {@value
 * #MAX_NAME_LENGTH} characters (code points); a blank one is null. {@code iat} is non-null by the
 * decoder's validators.
 */
public final class ConsolePrincipalConverter
    implements Converter<Jwt, AbstractAuthenticationToken> {

  /** Longest stored email ({@code users.email}). */
  static final int MAX_EMAIL_LENGTH = 320;

  /** Longest stored display name ({@code users.display_name}). */
  static final int MAX_NAME_LENGTH = 120;

  @Override
  public AbstractAuthenticationToken convert(Jwt jwt) {
    return new ConsoleAuthentication(principal(jwt), jwt);
  }

  static ConsolePrincipal principal(Jwt jwt) {
    String email = email(jwt.getClaimAsString("email"));
    boolean verified =
        email != null && Boolean.TRUE.equals(jwt.getClaimAsBoolean("email_verified"));
    return new ConsolePrincipal(
        jwt.getSubject(),
        jwt.getIssuedAt(),
        email,
        verified,
        displayName(jwt.getClaimAsString("name")));
  }

  /** The trimmed email, or null when it is absent, blank or longer than the column. */
  public static String email(String claim) {
    if (claim == null) {
      return null;
    }
    String trimmed = claim.trim();
    return trimmed.isEmpty() || trimmed.length() > MAX_EMAIL_LENGTH ? null : trimmed;
  }

  /**
   * The name without the characters {@link DisplayText} refuses, trimmed and cut to the column, or
   * null when blank.
   */
  public static String displayName(String claim) {
    if (claim == null) {
      return null;
    }
    StringBuilder cleaned = new StringBuilder(claim.length());
    claim.codePoints().filter(DisplayText::displayable).forEach(cleaned::appendCodePoint);
    String trimmed = cleaned.toString().strip();
    if (trimmed.isEmpty()) {
      return null;
    }
    if (trimmed.codePointCount(0, trimmed.length()) <= MAX_NAME_LENGTH) {
      return trimmed;
    }
    return trimmed.substring(0, trimmed.offsetByCodePoints(0, MAX_NAME_LENGTH));
  }
}
