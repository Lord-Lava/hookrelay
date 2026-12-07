package com.hookrelay.auth.user;

import java.util.List;
import java.util.UUID;

/**
 * What account deletion needs from the organizations ({@code docs/AUTH_PLAN.md} step A.7, H.1;
 * Section 5.11): declared here, in {@code auth.user}, and implemented in {@code organization}, so
 * {@code auth} never imports {@code organization} (the X-09/R4.2 hooks pattern). Both methods run
 * inside the caller's transaction, after the caller locked the deleting user's row {@code FOR NO
 * KEY UPDATE} (lock order step 2 of Section 5.6), and refuse to run outside one.
 *
 * <p>{@code confirmedAddress} is the deleting user's normalized email as the locked row holds it,
 * and only when live Keycloak confirmed it verified ({@code deletion_email_confirmed} and {@code
 * email_verified}); otherwise null. With an address, the implementation first takes the
 * normalized-address advisory lock of step A.4 (lock order step 3), so invitation creation for that
 * address serializes with the deletion; without one, no invitation of another holder of any address
 * is touched.
 */
public interface OrganizationOffboardingPort {

  /**
   * Transaction 1 of account deletion (H.1 step 1): locks, in ascending ID order, the user's
   * membership organizations and, with an address, the organizations holding an open invitation
   * (pending or expired) to it, then re-reads the memberships under those locks.
   *
   * <ul>
   *   <li>When the user is the only owner of one or more active organizations, nothing is changed
   *       and their IDs are returned, sorted; the caller rolls back and answers 409.
   *   <li>Otherwise every membership of the user is deleted (active and deactivated organizations),
   *       with one {@code USER_DELETED} audit row per organization left; with an address, every
   *       open invitation to it is revoked in every organization ({@code revoked_by_user_id} the
   *       deleting user) with one {@code INVITATION_REVOKED} row each of the system actor, whose
   *       details hold neither the address nor the user; an empty list is returned.
   * </ul>
   *
   * @param userId the deleting user, whose row the caller holds locked
   * @param confirmedAddress the live-confirmed verified normalized email, or null
   * @return the active organizations the user is the only owner of; empty when the memberships were
   *     removed
   * @throws IllegalStateException outside a transaction
   */
  List<UUID> lockAndRemoveMemberships(UUID userId, String confirmedAddress);

  /**
   * The cross-organization sweep of the pre-delete confirmation of {@code UserOffboardingJob} and
   * of transaction 2 (H.1 steps 3 and 4): under the address lock, locks the organizations holding
   * an open invitation to {@code confirmedAddress} in ascending ID order and revokes every such
   * invitation as {@link #lockAndRemoveMemberships} does.
   *
   * @param userId the deleting user, whose row the caller holds locked
   * @param confirmedAddress the live-confirmed verified normalized email
   * @return how many invitations were revoked
   * @throws IllegalStateException outside a transaction
   */
  int revokeOpenInvitations(UUID userId, String confirmedAddress);
}
