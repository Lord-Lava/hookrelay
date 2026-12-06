package com.hookrelay.auth.console.api;

import static com.hookrelay.console.ConsolePermission.Scope.AUTHENTICATED;

import com.hookrelay.auth.console.AllowUnverifiedEmail;
import com.hookrelay.auth.user.UserProvisioningService;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleMembershipQuery;
import com.hookrelay.console.ConsolePermission;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The signed-in user of the dashboard (step A.2 of {@code docs/AUTH_PLAN.md}; step A.3 adds the
 * memberships, A.7 {@code DELETE}). Only the backend-for-frontend calls it, with a Keycloak access
 * token; it exists only with {@code hookrelay.console.enabled} (component scanning finds it, so the
 * condition is repeated here as well as on {@code ConsoleConfiguration}). The memberships come
 * through the leaf interface {@link ConsoleMembershipQuery}, so {@code auth} does not depend on
 * {@code organization} (Section 5.11).
 */
@RestController
@RequestMapping("/v1/console/me")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ConsoleMeController {

  private final UserProvisioningService users;
  private final ConsoleMembershipQuery memberships;

  public ConsoleMeController(UserProvisioningService users, ConsoleMembershipQuery memberships) {
    this.users = users;
    this.memberships = memberships;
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
}
