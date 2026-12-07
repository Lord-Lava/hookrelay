package com.hookrelay.organization.api;

import com.hookrelay.auth.ProjectIdentity;
import com.hookrelay.auth.TenantContext;
import com.hookrelay.auth.UserActor;
import com.hookrelay.auth.console.ConsoleRequestMetrics;
import com.hookrelay.auth.console.ConsoleUserInterceptor;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.organization.application.ConsoleAccessService;
import com.hookrelay.organization.application.InsufficientRoleException;
import com.hookrelay.organization.application.OrganizationAccess;
import com.hookrelay.organization.application.OrganizationNotFoundException;
import com.hookrelay.organization.application.ProjectAccess;
import com.hookrelay.project.application.ProjectNotFoundException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Enforces each console handler's {@link ConsolePermission} ({@code docs/AUTH_PLAN.md} step A.3,
 * H.4; ADR-030). Registered for {@code /v1/console} after {@code ConsoleUserInterceptor}, so the
 * user is active and the email rule has passed.
 *
 * <ol>
 *   <li>{@code ORGANIZATION} scope: the path variable {@code organizationId}, {@code PROJECT}
 *       scope: {@code projectId}, is a selector; a value that is not a UUID is a 400. {@link
 *       ConsoleAccessService} resolves it through a membership of the token's user (one SQL
 *       statement; deactivated organizations never match) and checks the permission: no membership
 *       is 404, a role without it 403, both thrown so the exception handler writes the problem and
 *       counted as {@code not_found} and {@code forbidden}.
 *   <li>Only after both checks pass is the result stored: {@link ConsoleContext} gets the
 *       organization, project, role and permission the lookup returned, and a project route's
 *       {@link TenantContext} becomes that project with the caller as its {@link UserActor} (step
 *       A.5), so the existing services run unchanged and record the user as the actor.
 *   <li>{@code AUTHENTICATED} scope: nothing to check here.
 * </ol>
 *
 * <p>A handler that is not a controller method (the resource handler answering an unknown console
 * path with 404) passes, and so does Spring MVC's built-in answer to an {@code OPTIONS} request
 * ({@link ConsoleUserInterceptor#implicitOptions}), which runs no console code. A controller method
 * without the annotation cannot exist ({@link ConsolePermissionCoverageValidator} fails start-up);
 * should one appear, it is refused (fail closed). Nothing is cleared in {@code afterCompletion}:
 * {@code RequestContextCleanupFilter} clears every context in a {@code finally} (decision D-A17).
 */
public class ConsolePermissionInterceptor implements HandlerInterceptor {

  /** The path variable of {@link ConsolePermission.Scope#ORGANIZATION}. */
  public static final String ORGANIZATION_ID = "organizationId";

  /** The path variable of {@link ConsolePermission.Scope#PROJECT}. */
  public static final String PROJECT_ID = "projectId";

  private final ConsoleAccessService access;
  private final ConsoleRequestMetrics metrics;

  public ConsolePermissionInterceptor(ConsoleAccessService access, ConsoleRequestMetrics metrics) {
    this.access = access;
    this.metrics = metrics;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (!(handler instanceof HandlerMethod method)
        || ConsoleUserInterceptor.implicitOptions(request, handler)) {
      return true;
    }
    ConsolePermission required = method.getMethodAnnotation(ConsolePermission.class);
    if (required == null) {
      throw new IllegalStateException("A console handler has no @ConsolePermission");
    }
    switch (required.scope()) {
      case AUTHENTICATED -> {
        return true;
      }
      case ORGANIZATION -> authorizeOrganization(request, required);
      case PROJECT -> authorizeProject(request, required);
    }
    return true;
  }

  private void authorizeOrganization(HttpServletRequest request, ConsolePermission required) {
    ConsoleCaller caller = ConsoleContext.require();
    UUID selector = selector(request, ORGANIZATION_ID);
    OrganizationAccess granted;
    try {
      granted = access.authorizeOrganization(caller.userId(), selector, required.value());
    } catch (OrganizationNotFoundException notFound) {
      metrics.notFound();
      throw notFound;
    } catch (InsufficientRoleException forbidden) {
      metrics.forbidden();
      throw forbidden;
    }
    ConsoleContext.set(
        caller.withAccess(granted.organizationId(), null, granted.role(), required.value()));
  }

  private void authorizeProject(HttpServletRequest request, ConsolePermission required) {
    ConsoleCaller caller = ConsoleContext.require();
    UUID selector = selector(request, PROJECT_ID);
    ProjectAccess granted;
    try {
      granted = access.authorizeProject(caller.userId(), selector, required.value());
    } catch (ProjectNotFoundException notFound) {
      metrics.notFound();
      throw notFound;
    } catch (InsufficientRoleException forbidden) {
      metrics.forbidden();
      throw forbidden;
    }
    ConsoleContext.set(
        caller.withAccess(
            granted.organizationId(), granted.projectId(), granted.role(), required.value()));
    TenantContext.set(
        new ProjectIdentity(
            granted.organizationId(), granted.projectId(), new UserActor(caller.userId())));
  }

  /**
   * The selector path variable as a UUID in its canonical 8-4-4-4-12 form (either case).
   *
   * @throws InvalidRequestException when it is not one (400, the detail of a type mismatch)
   * @throws IllegalStateException when the mapping has no such variable, which the coverage check
   *     rules out at start-up
   */
  static UUID selector(HttpServletRequest request, String name) {
    Object attribute = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    Object value = attribute instanceof Map<?, ?> variables ? variables.get(name) : null;
    if (!(value instanceof String text)) {
      throw new IllegalStateException("The console route has no path variable " + name);
    }
    try {
      UUID id = UUID.fromString(text);
      if (id.toString().equalsIgnoreCase(text)) {
        return id;
      }
    } catch (IllegalArgumentException malformed) {
      // answered below with the fixed detail
    }
    throw new InvalidRequestException("Request parameter '" + name + "' has an invalid value");
  }
}
