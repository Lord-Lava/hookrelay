package com.hookrelay.organization.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.hookrelay.organization.domain.Member;
import java.time.Instant;
import java.util.UUID;

/**
 * A member ({@code docs/openapi.yaml} schema {@code Member}). Null values are sent as {@code null}.
 *
 * @param userId the member's user ID
 * @param email the member's stored email, or null (none, or a user whose account deletion is
 *     pending or done, step A.7)
 * @param displayName the member's display name, or null
 * @param role the member's role
 * @param joinedAt when the membership was created
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record MemberResponse(
    UUID userId, String email, String displayName, String role, Instant joinedAt) {

  static MemberResponse of(Member member) {
    return new MemberResponse(
        member.userId(),
        member.email(),
        member.displayName(),
        member.role().databaseValue(),
        member.joinedAt());
  }
}
