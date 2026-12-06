package com.hookrelay.auth.user;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A dashboard user, provisioned from the Keycloak subject of realm {@code hookrelay} (step A.2 of
 * {@code docs/AUTH_PLAN.md}, table {@code users}). The email, its verification flag and the display
 * name are the authoritative stored values ({@link UserProvisioningService}), not the claims of the
 * current token.
 *
 * @param id HookRelay's user ID
 * @param subject the Keycloak subject ({@code sub})
 * @param email the email as given, trimmed, or null
 * @param emailVerified whether that email is verified; false while a claim conflict is unresolved
 * @param displayName the {@code name} claim without control characters, or null
 * @param status the lifecycle state
 * @param emailClaimsIat the {@code iat} of the token the claims were taken from, or null
 * @param emailClaimsConflicted whether two tokens with the same {@code iat} disagreed and live
 *     Keycloak could not settle it yet
 * @param deletionEmailConfirmed step A.7's deletion flag
 * @param createdAt when the row was created
 */
public record User(
    UUID id,
    String subject,
    String email,
    boolean emailVerified,
    String displayName,
    UserStatus status,
    Instant emailClaimsIat,
    boolean emailClaimsConflicted,
    boolean deletionEmailConfirmed,
    Instant createdAt) {

  public User {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(subject, "subject");
    Objects.requireNonNull(status, "status");
  }

  public boolean active() {
    return status == UserStatus.ACTIVE;
  }
}
