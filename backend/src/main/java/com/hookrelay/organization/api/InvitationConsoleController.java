package com.hookrelay.organization.api;

import static com.hookrelay.console.ConsolePermission.Scope.ORGANIZATION;

import com.hookrelay.common.pagination.Page;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.notification.repository.EmailMessageRepository.DeliveryState;
import com.hookrelay.organization.application.InvitationService;
import com.hookrelay.organization.application.InvitationService.CreatedInvitation;
import com.hookrelay.organization.domain.Invitation;
import java.util.List;
import java.util.Map;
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

  /**
   * Invites an address; its accept link goes to the invitee by email, never into the response
   * ({@code docs/EMAIL_PLAN.md} D-E05). Re-inviting an address with an open invitation is the
   * resend: it revokes the old one, whose link stops working.
   */
  @PostMapping
  @ConsolePermission(value = Permission.INVITATION_MANAGE, scope = ORGANIZATION)
  public ResponseEntity<CreatedInvitationResponse> create(@RequestBody InvitationRequest body) {
    String email = body.validatedEmail();
    Role role = body.validatedRole();
    UUID organizationId = ConsoleContext.require().organizationId();
    CreatedInvitation created = invitations.create(organizationId, email, role);
    Invitation invitation = created.invitation();
    DeliveryState delivery =
        invitations.deliveries(organizationId, List.of(invitation.id())).get(invitation.id());
    return ResponseEntity.status(HttpStatus.CREATED)
        .cacheControl(CacheControl.noStore())
        .body(new CreatedInvitationResponse(InvitationResponse.of(invitation, delivery)));
  }

  /** A page of open invitations (pending and expired), newest first. */
  @GetMapping
  @ConsolePermission(value = Permission.INVITATION_MANAGE, scope = ORGANIZATION)
  public ResponseEntity<InvitationListResponse> list(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    UUID organizationId = ConsoleContext.require().organizationId();
    Page<Invitation> page = invitations.list(organizationId, limit, cursor);
    Map<UUID, DeliveryState> deliveries =
        invitations.deliveries(organizationId, page.items().stream().map(Invitation::id).toList());
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new InvitationListResponse(
                page.items().stream()
                    .map(invitation ->
                        InvitationResponse.of(invitation, deliveries.get(invitation.id())))
                    .toList(),
                page.nextCursor()));
  }

  /** Revokes an open invitation. */
  @DeleteMapping("/{invitationId}")
  @ConsolePermission(value = Permission.INVITATION_MANAGE, scope = ORGANIZATION)
  public ResponseEntity<Void> revoke(@PathVariable UUID invitationId) {
    invitations.revoke(ConsoleContext.require().organizationId(), invitationId);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }
}
