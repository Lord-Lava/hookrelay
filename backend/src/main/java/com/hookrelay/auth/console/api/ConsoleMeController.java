package com.hookrelay.auth.console.api;

import static com.hookrelay.console.ConsolePermission.Scope.AUTHENTICATED;

import com.hookrelay.auth.console.AllowUnverifiedEmail;
import com.hookrelay.auth.user.AccountDeletionNotConfirmedException;
import com.hookrelay.auth.user.UserOffboardingService;
import com.hookrelay.auth.user.UserOffboardingService.Outcome;
import com.hookrelay.auth.user.UserProvisioningService;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleMembershipQuery;
import com.hookrelay.console.ConsolePermission;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The signed-in user of the dashboard (step A.2 of {@code docs/AUTH_PLAN.md}; step A.3 adds the
 * memberships, A.7 the account deletion). Only the backend-for-frontend calls it, with a Keycloak
 * access token; it exists only with {@code hookrelay.console.enabled} (component scanning finds it,
 * so the condition is repeated here as well as on {@code ConsoleConfiguration}). The memberships
 * come through the leaf interface {@link ConsoleMembershipQuery}, so {@code auth} does not depend
 * on {@code organization} (Section 5.11).
 */
@RestController
@RequestMapping("/v1/console/me")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ConsoleMeController {

  private final UserProvisioningService users;
  private final ConsoleMembershipQuery memberships;
  private final UserOffboardingService offboarding;

  public ConsoleMeController(
      UserProvisioningService users,
      ConsoleMembershipQuery memberships,
      UserOffboardingService offboarding) {
    this.users = users;
    this.memberships = memberships;
    this.offboarding = offboarding;
  }

  /**
   * The caller's profile and memberships of active organizations; allowed before the email is
   * verified, so the dashboard can say so.
   */
  @GetMapping
  @AllowUnverifiedEmail
  @ConsolePermission(scope = AUTHENTICATED)
  public ResponseEntity<ConsoleMeResponse> me() {
    UUID userId = ConsoleContext.require().userId();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            ConsoleMeResponse.of(
                users.requireActive(userId), memberships.activeMembershipsOf(userId)));
  }

  /**
   * Deletes the caller's account (step A.7, H.1): 204 once the Keycloak user is deleted and the row
   * anonymised, 202 while Keycloak could not be reached (the offboarding job completes it); from
   * either answer on, every console request of the user is 401. Refused with 409 while the caller
   * is the only owner of an active organization. Requires the exact confirmation header; allowed
   * with an unverified email (such a user holds no membership).
   */
  @DeleteMapping
  @AllowUnverifiedEmail
  @ConsolePermission(scope = AUTHENTICATED)
  public ResponseEntity<AccountDeletionResponse> delete(
      @RequestHeader(name = AccountDeletionNotConfirmedException.HEADER, required = false)
          String confirmation) {
    if (!AccountDeletionNotConfirmedException.VALUE.equals(confirmation)) {
      throw new AccountDeletionNotConfirmedException();
    }
    ConsoleCaller caller = ConsoleContext.require();
    if (offboarding.requestDeletion(caller.userId(), caller.subject()) == Outcome.DELETED) {
      return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
    return ResponseEntity.accepted()
        .cacheControl(CacheControl.noStore())
        .body(AccountDeletionResponse.pending());
  }
}
