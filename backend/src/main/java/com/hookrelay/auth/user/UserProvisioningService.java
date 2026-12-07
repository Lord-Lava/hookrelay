package com.hookrelay.auth.user;

import com.hookrelay.auth.console.ConsolePrincipal;
import com.hookrelay.auth.user.UserRepository.StoredUser;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Resolves the {@code users} row of a console request's token (step A.2 of {@code
 * docs/AUTH_PLAN.md}, H.3), creating it on the subject's first request.
 *
 * <ul>
 *   <li>One indexed read by subject. A row that is not {@code ACTIVE} is refused ({@link
 *       ConsoleUserInactiveException}, 401).
 *   <li>No write when the row is not conflicted, the token is not newer than the stored claims'
 *       {@code iat} watermark, it either is older or carries the same claims, and the row was seen
 *       in the last 60 seconds: then the stored row is the answer.
 *   <li>Otherwise one upsert in its own short transaction (the statement), which takes the token's
 *       claims only when its {@code iat} is newer than the watermark, so an older token never
 *       restores an earlier email or verified flag, and a newer one advances the watermark even
 *       with matching claims (the {@code A -> B -> A} replay race).
 *   <li>A token whose {@code iat} equals the watermark (Keycloak issues whole seconds) but whose
 *       claims disagree with the row, or a row still marked conflicted, is settled with the
 *       identity provider's live claims, asked before the statement and outside any transaction. If
 *       it cannot answer, the upsert fails closed: the stored email and name stay, the verification
 *       flag becomes false and the row is marked conflicted until a live answer or a strictly newer
 *       token settles it.
 * </ul>
 *
 * <p>The caller's per-request charge ({@code chargeRequest}, the console's request window) runs
 * exactly once per resolution: before the live lookup when there is one, so the window bounds how
 * often a user's requests can make the identity provider be asked (each lookup can hold the request
 * thread for seconds), and otherwise once the user is known. An inactive user is refused before it.
 *
 * <p>Concurrent first requests of one subject create exactly one row (unique constraint and {@code
 * ON CONFLICT}). The request's own work runs after this method returned.
 */
public class UserProvisioningService {

  private final UserRepository users;
  private final AuthoritativeUserClaimsLookup authoritativeClaims;

  public UserProvisioningService(
      UserRepository users, AuthoritativeUserClaimsLookup authoritativeClaims) {
    this.users = users;
    this.authoritativeClaims = authoritativeClaims;
  }

  /**
   * @param principal the validated token's principal
   * @param accessToken the request's access token, passed to the live lookup only; never stored or
   *     logged
   * @param chargeRequest charges the request to the user's ID; called exactly once, before the live
   *     lookup if there is one, and its exception (a 429) ends the resolution
   * @return the active user, with its authoritative stored claims
   * @throws ConsoleUserInactiveException when the subject's user is not active
   */
  public User resolve(
      ConsolePrincipal principal, String accessToken, Consumer<UUID> chargeRequest) {
    Optional<StoredUser> stored = users.findBySubject(principal.subject());
    if (stored.isPresent()) {
      User row = stored.get().user();
      if (!row.active()) {
        throw new ConsoleUserInactiveException();
      }
      if (unchanged(row, principal) && stored.get().seenRecently()) {
        chargeRequest.accept(row.id());
        return row;
      }
    }
    AuthoritativeClaims claims =
        new AuthoritativeClaims(
            principal.email(), principal.emailVerified(), principal.displayName());
    boolean authoritativeResolved = false;
    boolean charged = false;
    if (stored.isPresent() && equalIatConflict(stored.get().user(), principal)) {
      chargeRequest.accept(stored.get().user().id());
      charged = true;
      Optional<AuthoritativeClaims> live = authoritativeClaims.lookup(principal, accessToken);
      if (live.isPresent()) {
        claims = live.get();
        authoritativeResolved = true;
      }
    }
    User user =
        users
            .upsertFromToken(
                UUID.randomUUID(),
                principal.subject(),
                claims,
                principal.issuedAt(),
                authoritativeResolved)
            .orElseThrow(ConsoleUserInactiveException::new);
    if (!charged) {
      chargeRequest.accept(user.id());
    }
    return user;
  }

  /** The active user with this ID, as {@link #resolve} last stored it. */
  public User requireActive(UUID userId) {
    return users
        .findById(userId)
        .filter(User::active)
        .orElseThrow(ConsoleUserInactiveException::new);
  }

  /**
   * Whether the token can change nothing but {@code last_seen_at}: the row is settled, and the
   * token is older than its watermark, or exactly as old with the same claims. A newer token always
   * writes (it advances the watermark).
   */
  static boolean unchanged(User row, ConsolePrincipal principal) {
    if (row.emailClaimsConflicted() || row.emailClaimsIat() == null) {
      return false;
    }
    if (principal.issuedAt().isAfter(row.emailClaimsIat())) {
      return false;
    }
    return principal.issuedAt().isBefore(row.emailClaimsIat()) || claimsMatch(row, principal);
  }

  /**
   * An equal-{@code iat} token that disagrees with the stored email or verification flag, or meets
   * a row whose conflict is still unresolved.
   */
  static boolean equalIatConflict(User row, ConsolePrincipal principal) {
    return row.emailClaimsIat() != null
        && principal.issuedAt().equals(row.emailClaimsIat())
        && (row.emailClaimsConflicted() || !claimsMatch(row, principal));
  }

  /** The email (compared as {@code email_normalized}) and the verification flag are the same. */
  private static boolean claimsMatch(User row, ConsolePrincipal principal) {
    return Objects.equals(normalized(row.email()), normalized(principal.email()))
        && row.emailVerified() == principal.emailVerified();
  }

  private static String normalized(String email) {
    return email == null ? null : email.toLowerCase(Locale.ROOT);
  }
}
