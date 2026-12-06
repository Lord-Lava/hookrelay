package com.hookrelay.auth.keycloak;

import com.hookrelay.auth.console.ConsolePrincipal;
import com.hookrelay.auth.user.AuthoritativeClaims;
import com.hookrelay.auth.user.AuthoritativeUserClaimsLookup;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Settles a same-second claim conflict of provisioning with the Keycloak Admin REST API ({@code
 * docs/AUTH_PLAN.md} A.2 H.3, A.7 D): the user's live email, verification flag and name, read by
 * the service account with {@link KeycloakAdminClient#getUser}. Used instead of the OIDC {@code
 * userinfo} endpoint whenever the admin client is configured ({@code ConsoleConfiguration}). A user
 * Keycloak no longer has, or an admin API that cannot answer, is an empty result: the caller fails
 * closed. Never called inside a database transaction (the client refuses that).
 */
public class KeycloakAdminClaimsLookup implements AuthoritativeUserClaimsLookup {

  private static final Logger LOG = LoggerFactory.getLogger(KeycloakAdminClaimsLookup.class);

  private final KeycloakAdminClient keycloak;

  public KeycloakAdminClaimsLookup(KeycloakAdminClient keycloak) {
    this.keycloak = keycloak;
  }

  /** The access token is not needed: the service account asks for the token's subject. */
  @Override
  public Optional<AuthoritativeClaims> lookup(ConsolePrincipal principal, String accessToken) {
    try {
      Optional<KeycloakUser> user = keycloak.getUser(principal.subject());
      if (user.isEmpty()) {
        LOG.warn("Keycloak has no user for the token's subject; claim conflict left unresolved");
      }
      return user.map(
          live -> new AuthoritativeClaims(live.email(), live.emailVerified(), live.displayName()));
    } catch (KeycloakAdminUnavailableException unavailable) {
      LOG.warn(
          "Keycloak admin lookup failed: {}; claim conflict left unresolved",
          unavailable.getClass().getSimpleName());
      return Optional.empty();
    }
  }
}
