package com.hookrelay.auth.keycloak;

/**
 * A Keycloak user as the Admin REST API reports it now ({@code GET
 * /admin/realms/{realm}/users/{id}}, step A.7 of {@code docs/AUTH_PLAN.md}, H.2), normalized like
 * token claims ({@code ConsolePrincipalConverter}).
 *
 * @param email the trimmed email of at most 320 characters, or null
 * @param emailVerified whether that email is verified; false when it is null
 * @param displayName first and last name as Keycloak's full-name mapper joins them for the {@code
 *     name} claim, without control characters and at most 120 characters, or null
 */
public record KeycloakUser(String email, boolean emailVerified, String displayName) {

  public KeycloakUser {
    emailVerified = emailVerified && email != null;
  }
}
