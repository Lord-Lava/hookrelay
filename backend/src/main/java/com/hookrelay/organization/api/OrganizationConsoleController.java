package com.hookrelay.organization.api;

import static com.hookrelay.console.ConsolePermission.Scope.AUTHENTICATED;
import static com.hookrelay.console.ConsolePermission.Scope.ORGANIZATION;

import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import com.hookrelay.organization.application.OrganizationDeactivationService;
import com.hookrelay.organization.application.OrganizationService;
import com.hookrelay.organization.domain.MemberOrganization;
import java.net.URI;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Organizations of the console ({@code docs/AUTH_PLAN.md} step A.3, F; ADR-030). The organization a
 * route acts on is the one {@code ConsolePermissionInterceptor} authorized ({@link
 * ConsoleCaller#organizationId()}), never the raw path value or a body field. Step A.7 adds the
 * owner's deactivation. Exists only with {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console/organizations")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class OrganizationConsoleController {

  private final OrganizationService organizations;
  private final OrganizationDeactivationService deactivation;

  public OrganizationConsoleController(
      OrganizationService organizations, OrganizationDeactivationService deactivation) {
    this.organizations = organizations;
    this.deactivation = deactivation;
  }

  /** The caller's active organizations, by name. */
  @GetMapping
  @ConsolePermission(scope = AUTHENTICATED)
  public ResponseEntity<OrganizationListResponse> list() {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new OrganizationListResponse(
                organizations.listFor(ConsoleContext.require().userId()).stream()
                    .map(OrganizationResponse::of)
                    .toList()));
  }

  /** Creates an organization; the caller becomes its owner. */
  @PostMapping
  @ConsolePermission(scope = AUTHENTICATED)
  public ResponseEntity<OrganizationResponse> create(@RequestBody OrganizationNameRequest body) {
    MemberOrganization created =
        organizations.create(ConsoleContext.require().userId(), body.validatedName());
    return ResponseEntity.created(
            URI.create("/v1/console/organizations/" + created.organization().id()))
        .cacheControl(CacheControl.noStore())
        .body(OrganizationResponse.of(created));
  }

  /** The organization, with the caller's role. */
  @GetMapping("/{organizationId}")
  @ConsolePermission(value = Permission.ORG_READ, scope = ORGANIZATION)
  public ResponseEntity<OrganizationResponse> get() {
    ConsoleCaller caller = ConsoleContext.require();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(OrganizationResponse.of(organizations.get(caller.organizationId(), caller.role())));
  }

  /** Renames the organization. */
  @PatchMapping("/{organizationId}")
  @ConsolePermission(value = Permission.ORG_UPDATE, scope = ORGANIZATION)
  public ResponseEntity<OrganizationResponse> rename(@RequestBody OrganizationNameRequest body) {
    String name = body.validatedName();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            OrganizationResponse.of(
                organizations.rename(ConsoleContext.require().organizationId(), name)));
  }

  /**
   * Deactivates the organization (step A.7): every API key of its projects and every open
   * invitation revoked, console access ended, accepted work still delivered. Owners only, with the
   * current name typed as confirmation.
   */
  @PostMapping("/{organizationId}/deactivate")
  @ConsolePermission(value = Permission.ORG_DEACTIVATE, scope = ORGANIZATION)
  public ResponseEntity<OrganizationDeactivationResponse> deactivate(
      @RequestBody OrganizationDeactivationRequest body) {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            OrganizationDeactivationResponse.of(
                deactivation.deactivate(
                    ConsoleContext.require().organizationId(), body.confirmName())));
  }
}
