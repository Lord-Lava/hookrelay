package com.hookrelay.organization.domain;

/**
 * The state of an open invitation as the invitation list shows it ({@code docs/AUTH_PLAN.md} step
 * A.4, F). Derived from {@code expires_at} and the database clock when the row is read, never
 * stored: an open invitation (neither accepted nor revoked) is {@link #PENDING} until it expires
 * and {@link #EXPIRED} afterwards. Accepted and revoked invitations are never listed.
 */
public enum InvitationStatus {
  /** Open and not expired: it can be accepted. */
  PENDING,
  /** Open but past {@code expires_at}: it can no longer be accepted, only revoked or replaced. */
  EXPIRED
}
