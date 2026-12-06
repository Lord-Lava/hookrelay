package com.hookrelay.auth.console.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hookrelay.auth.user.User;
import java.util.UUID;

/**
 * {@code GET /v1/console/me} ({@code docs/openapi.yaml} schema {@code ConsoleMe}): the caller's
 * stored, authoritative profile. Null values are sent as {@code null}, not left out (the
 * application's default inclusion is non-null). Step A.3 adds the memberships.
 *
 * @param id the HookRelay user ID
 * @param email the email, or null
 * @param emailVerified whether the email is verified
 * @param displayName the display name, or null
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ConsoleMeResponse(UUID id, String email, boolean emailVerified, String displayName) {

  static ConsoleMeResponse of(User user) {
    return new ConsoleMeResponse(user.id(), user.email(), user.emailVerified(), user.displayName());
  }
}
