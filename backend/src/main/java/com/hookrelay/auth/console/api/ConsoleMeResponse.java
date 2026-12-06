package com.hookrelay.auth.console.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hookrelay.auth.user.User;
import com.hookrelay.console.ConsoleMembershipQuery.MembershipSummary;
import java.util.List;
import java.util.UUID;

/**
 * {@code GET /v1/console/me} ({@code docs/openapi.yaml} schema {@code ConsoleMe}): the caller's
 * stored, authoritative profile and, from step A.3, the caller's memberships of active
 * organizations, by organization name, at most 100. Null values are sent as {@code null}, not left
 * out (the application's default inclusion is non-null).
 *
 * @param id the HookRelay user ID
 * @param email the email, or null
 * @param emailVerified whether the email is verified
 * @param displayName the display name, or null
 * @param memberships the memberships of active organizations
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ConsoleMeResponse(
    UUID id,
    String email,
    boolean emailVerified,
    String displayName,
    List<ConsoleMembershipResponse> memberships) {

  static ConsoleMeResponse of(User user, List<MembershipSummary> memberships) {
    return new ConsoleMeResponse(
        user.id(),
        user.email(),
        user.emailVerified(),
        user.displayName(),
        memberships.stream().map(ConsoleMembershipResponse::of).toList());
  }
}
