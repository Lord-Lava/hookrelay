package com.hookrelay.console;

import java.util.Objects;
import java.util.UUID;

/**
 * The authenticated dashboard user of one console request, set by {@code ConsoleUserInterceptor}
 * after every console check passed (step A.2 of {@code docs/AUTH_PLAN.md}; A.3 adds the
 * organization, the project and the role of the membership the request acts through).
 *
 * @param userId the HookRelay user ({@code users.id})
 * @param subject the Keycloak subject ({@code sub}) the user is provisioned from
 * @param emailVerified the user's stored, authoritative verification flag (not the token's claim)
 */
public record ConsoleCaller(UUID userId, String subject, boolean emailVerified) {

  public ConsoleCaller {
    Objects.requireNonNull(userId, "userId");
    Objects.requireNonNull(subject, "subject");
  }
}
