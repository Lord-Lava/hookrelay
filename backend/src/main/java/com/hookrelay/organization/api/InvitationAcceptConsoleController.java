package com.hookrelay.organization.api;

import static com.hookrelay.console.ConsolePermission.Scope.AUTHENTICATED;

import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.organization.application.InvitationService;
import com.hookrelay.organization.application.InvitationService.AcceptedInvitation;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Acceptance of an invitation by the signed-in user ({@code docs/AUTH_PLAN.md} step A.4, F, H.3;
 * ADR-030 amendment). The route has no organization selector: the token names the invitation, and
 * {@link InvitationService#accept} checks, under the user's and the organization's row locks, that
 * the user is active with a verified address equal to the invited one. The verified email is also
 * required by {@code ConsoleUserInterceptor} before this runs. Exists only with {@code
 * hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/invitations")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class InvitationAcceptConsoleController {

  private final InvitationService invitations;

  public InvitationAcceptConsoleController(InvitationService invitations) {
    this.invitations = invitations;
  }

  /** Accepts the invitation of the body's token. */
  @PostMapping("/accept")
  @ConsolePermission(scope = AUTHENTICATED)
  public ResponseEntity<InvitationAcceptResponse> accept(
      @RequestBody InvitationAcceptRequest body) {
    String token = body.validatedToken();
    AcceptedInvitation accepted = invitations.accept(ConsoleContext.require().userId(), token);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new InvitationAcceptResponse(
                accepted.organizationId(),
                accepted.organizationName(),
                accepted.role().databaseValue()));
  }
}
