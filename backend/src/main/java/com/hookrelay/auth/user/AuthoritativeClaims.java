package com.hookrelay.auth.user;

/**
 * A user's live email, verification flag and display name as the identity provider reports them
 * now, normalized like token claims ({@code ConsolePrincipalConverter}).
 *
 * @param email the trimmed email of at most 320 characters, or null
 * @param emailVerified whether it is verified; false when the email is null
 * @param displayName the name without control characters, at most 120 characters, or null
 */
public record AuthoritativeClaims(String email, boolean emailVerified, String displayName) {

  public AuthoritativeClaims {
    emailVerified = emailVerified && email != null;
  }
}
