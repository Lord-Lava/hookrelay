package com.hookrelay.organization.domain;

import com.hookrelay.console.Role;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * An open invitation of an organization ({@code organization_invitations}, step A.4 of {@code
 * docs/AUTH_PLAN.md}; ADR-030 amendment) as the console shows it. The token is not part of it: only
 * its SHA-256 is stored, and the token itself is returned once, by the call that created it.
 *
 * @param id the invitation ID
 * @param organizationId the inviting organization
 * @param email the invited address, normalized (lower case)
 * @param role the role the invitation grants
 * @param status pending or expired, by the database clock at the time of the read
 * @param createdAt when it was created
 * @param expiresAt when it stops being acceptable
 * @param createdByUserId the inviting user
 * @param createdByEmail the inviting user's stored email, or null (a deleted user)
 */
public record Invitation(
    UUID id,
    UUID organizationId,
    String email,
    Role role,
    InvitationStatus status,
    Instant createdAt,
    Instant expiresAt,
    UUID createdByUserId,
    String createdByEmail) {

  /** Shortest invited address, in characters. */
  public static final int MIN_EMAIL_LENGTH = 3;

  /** Longest invited address, in characters (the {@code email_normalized} column). */
  public static final int MAX_EMAIL_LENGTH = 320;

  public Invitation {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(organizationId, "organizationId");
    Objects.requireNonNull(email, "email");
    Objects.requireNonNull(role, "role");
    Objects.requireNonNull(status, "status");
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(expiresAt, "expiresAt");
    Objects.requireNonNull(createdByUserId, "createdByUserId");
  }
}
