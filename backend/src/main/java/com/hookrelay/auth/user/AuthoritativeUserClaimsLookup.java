package com.hookrelay.auth.user;

import com.hookrelay.auth.console.ConsolePrincipal;
import java.util.Optional;

/**
 * Reads a user's live claims from the identity provider to settle a conflict between two tokens
 * with the same whole-second {@code iat} ({@code docs/AUTH_PLAN.md} A.2 H.3). Called outside any
 * database transaction, and only for such a conflict; normal requests never reach it. Step A.2
 * implements it with the OIDC {@code userinfo} endpoint and the request's own access token; A.7
 * adds Keycloak's Admin API.
 */
public interface AuthoritativeUserClaimsLookup {

  /**
   * @param principal the validated token's principal
   * @param accessToken the request's access token, needed by the {@code userinfo} endpoint; never
   *     logged
   * @return the live claims, or empty when the identity provider cannot be asked or does not answer
   *     for exactly this subject (the caller then fails closed)
   */
  Optional<AuthoritativeClaims> lookup(ConsolePrincipal principal, String accessToken);
}
