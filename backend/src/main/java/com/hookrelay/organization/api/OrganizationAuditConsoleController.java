package com.hookrelay.organization.api;

import static com.hookrelay.console.ConsolePermission.Scope.ORGANIZATION;

import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import com.hookrelay.organization.application.OrganizationAuditService;
import com.hookrelay.organization.application.Page;
import com.hookrelay.organization.domain.AuditEvent;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The organization audit log for owners and admins ({@code docs/AUTH_PLAN.md} step A.3, F, H.6;
 * ADR-031): keyset pages, newest first, optionally narrowed to one of the organization's projects.
 * Exists only with {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/organizations/{organizationId}/audit-events")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class OrganizationAuditConsoleController {

  private final OrganizationAuditService audit;

  public OrganizationAuditConsoleController(OrganizationAuditService audit) {
    this.audit = audit;
  }

  /** A page of audit rows, newest first. */
  @GetMapping
  @ConsolePermission(value = Permission.AUDIT_READ, scope = ORGANIZATION)
  public ResponseEntity<AuditEventListResponse> list(
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String cursor,
      @RequestParam(required = false) UUID projectId) {
    Page<AuditEvent> page =
        audit.page(ConsoleContext.require().organizationId(), projectId, limit, cursor);
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new AuditEventListResponse(
                page.items().stream().map(AuditEventResponse::of).toList(), page.nextCursor()));
  }
}
