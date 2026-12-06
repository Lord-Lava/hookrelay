package com.hookrelay.organization.api;

import static com.hookrelay.console.ConsolePermission.Scope.ORGANIZATION;

import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.organization.application.MembershipService;
import com.hookrelay.organization.application.Page;
import com.hookrelay.organization.domain.Member;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Members of an organization ({@code docs/AUTH_PLAN.md} step A.3, F, H.2, H.3; ADR-030). Every
 * route is annotated {@code MEMBER_READ}, so any member passes the permission interceptor; changing
 * or removing another member needs {@code MEMBER_MANAGE} and the rank rule, a self-change the self
 * rule, both applied by {@link MembershipService} under the organization lock. Exists only with
 * {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/organizations/{organizationId}/members")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class MemberConsoleController {

  private final MembershipService memberships;

  public MemberConsoleController(MembershipService memberships) {
    this.memberships = memberships;
  }

  /** A page of members by joinedAt, then userId. */
  @GetMapping
  @ConsolePermission(value = Permission.MEMBER_READ, scope = ORGANIZATION)
  public ResponseEntity<MemberListResponse> list(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor) {
    Page<Member> page = memberships.list(ConsoleContext.require().organizationId(), limit, cursor);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new MemberListResponse(
                page.items().stream().map(MemberResponse::of).toList(), page.nextCursor()));
  }

  /** Sets a member's role, the caller's own included. */
  @PatchMapping("/{userId}")
  @ConsolePermission(value = Permission.MEMBER_READ, scope = ORGANIZATION)
  public ResponseEntity<MemberResponse> changeRole(
      @PathVariable UUID userId, @RequestBody MemberRoleRequest body) {
    Role role = body.validatedRole();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            MemberResponse.of(
                memberships.changeRole(ConsoleContext.require().organizationId(), userId, role)));
  }

  /** Removes a member, or lets the caller leave. */
  @DeleteMapping("/{userId}")
  @ConsolePermission(value = Permission.MEMBER_READ, scope = ORGANIZATION)
  public ResponseEntity<Void> remove(@PathVariable UUID userId) {
    memberships.remove(ConsoleContext.require().organizationId(), userId);
    return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
  }
}
