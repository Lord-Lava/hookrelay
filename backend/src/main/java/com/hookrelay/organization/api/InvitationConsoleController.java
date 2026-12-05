package com.hookrelay.organization.api;

import static com.hookrelay.console.ConsolePermission.Scope.ORGANIZATION;

import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.organization.application.InvitationService;
import com.hookrelay.organization.application.InvitationService.CreatedInvitation;
import com.hookrelay.organization.application.Page;
import com.hookrelay.organization.domain.Invitation;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Invitations of an organization ({@code docs/AUTH_PLAN.md} step A.4, F, H.1, H.2; ADR-030
 * amendment): create, list the open ones, revoke. Every route needs {@code INVITATION_MANAGE}
 * (owner, admin); creation and revocation also apply the rank rule to the role, inside {@link
 * InvitationService}'s transaction under the organization lock. The organization is always the
 * authorized selector, never a body field. Exists only with {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/organizations/{organizationId}/invitations")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class InvitationConsoleController {

  private final InvitationService invitations;

  public InvitationConsoleController(InvitationService invitations) {
    this.invitations = invitations;
  }

  /** Invites an address; the response holds the only copy of the accept link's token. */
  @PostMapping
  @ConsolePermission(value = Permission.INVITATION_MANAGE, scope = ORGANIZATION)
  public ResponseEntity<CreatedInvitationResponse> create(@RequestBody InvitationRequest body) {
    String email = body.validatedEmail();
    Role role = body.validatedRole();
    CreatedInvitation created =
        invitations.create(ConsoleContext.require().organizationId(), email, role);
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(
            new CreatedInvitationResponse(
                InvitationResponse.of(created.invitation()), created.acceptUrl()));
  }

  /** A page of open invitations (pending and expired), newest first. */
  @GetMapping
  @ConsolePermission(value = Permission.INVITATION_MANAGE, scope = ORGANIZATION)
  public ResponseEntity<InvitationListResponse> list(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    Page<Invitation> page =
        invitations.list(ConsoleContext.require().organizationId(), limit, cursor);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new InvitationListResponse(
                page.items().stream().map(InvitationResponse::of).toList(), page.nextCursor()));
  }

  /** Revokes an open invitation. */
  @DeleteMapping("/{invitationId}")
  @ConsolePermission(value = Permission.INVITATION_MANAGE, scope = ORGANIZATION)
  public ResponseEntity<Void> revoke(@PathVariable UUID invitationId) {
    invitations.revoke(ConsoleContext.require().organizationId(), invitationId);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }
}
