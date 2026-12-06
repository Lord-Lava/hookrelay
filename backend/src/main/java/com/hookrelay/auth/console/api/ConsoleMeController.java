package com.hookrelay.auth.console.api;

import com.hookrelay.auth.console.AllowUnverifiedEmail;
import com.hookrelay.auth.user.UserProvisioningService;
import com.hookrelay.console.ConsoleContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The signed-in user of the dashboard (step A.2 of {@code docs/AUTH_PLAN.md}; A.3 adds memberships,
 * A.7 {@code DELETE}). Only the backend-for-frontend calls it, with a Keycloak access token; it
 * exists only with {@code hookrelay.console.enabled} (component scanning finds it, so the condition
 * is repeated here as well as on {@code ConsoleConfiguration}).
 */
@RestController
@RequestMapping("/v1/console/me")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ConsoleMeController {

  private final UserProvisioningService users;

  public ConsoleMeController(UserProvisioningService users) {
    this.users = users;
  }

  /** The caller's profile; allowed before the email is verified, so the dashboard can say so. */
  @GetMapping
  @AllowUnverifiedEmail
  public ResponseEntity<ConsoleMeResponse> me() {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(ConsoleMeResponse.of(users.requireActive(ConsoleContext.require().userId())));
  }
}
