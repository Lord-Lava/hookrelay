package com.hookrelay.project.api;

import static com.hookrelay.console.ConsolePermission.Scope.ORGANIZATION;
import static com.hookrelay.console.ConsolePermission.Scope.PROJECT;

import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import com.hookrelay.project.application.ProjectService;
import com.hookrelay.project.domain.Project;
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
 * Projects of the console ({@code docs/AUTH_PLAN.md} step A.5, F; ADR-031 amendment): list and
 * create an organization's projects, read and rename one. The organization and the project a route
 * acts on are the ones {@code ConsolePermissionInterceptor} authorized ({@link
 * ConsoleCaller#organizationId()}, {@link ConsoleCaller#projectId()}), never the raw path value or
 * a body field. Depends on {@code console} only, never on {@code organization} (Section 5.11).
 * Exists only with {@code hookrelay.console.enabled}.
 */
@RestController
@RequestMapping("/v1/console")
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
public class ProjectConsoleController {

  private final ProjectService projects;

  public ProjectConsoleController(ProjectService projects) {
    this.projects = projects;
  }

  /** The organization's projects, by name. */
  @GetMapping("/organizations/{organizationId}/projects")
  @ConsolePermission(value = Permission.PROJECT_READ, scope = ORGANIZATION)
  public ResponseEntity<ProjectListResponse> list() {
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            new ProjectListResponse(
                projects.list(ConsoleContext.require().organizationId()).stream()
                    .map(ProjectResponse::of)
                    .toList()));
  }

  /** Creates a project in the organization. */
  @PostMapping("/organizations/{organizationId}/projects")
  @ConsolePermission(value = Permission.PROJECT_MANAGE, scope = ORGANIZATION)
  public ResponseEntity<ProjectResponse> create(@RequestBody ProjectCreateRequest body) {
    String name = body.validatedName();
    Project created =
        projects.create(
            ConsoleContext.require().organizationId(), name, body.validatedEnvironment());
    return ResponseEntity.created(URI.create("/v1/console/projects/" + created.id()))
        .cacheControl(CacheControl.noStore())
        .body(ProjectResponse.of(created));
  }

  /** The project. */
  @GetMapping("/projects/{projectId}")
  @ConsolePermission(value = Permission.PROJECT_READ, scope = PROJECT)
  public ResponseEntity<ProjectResponse> get() {
    ConsoleCaller caller = ConsoleContext.require();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(ProjectResponse.of(projects.get(caller.organizationId(), caller.projectId())));
  }

  /** Renames the project; its environment never changes. */
  @PatchMapping("/projects/{projectId}")
  @ConsolePermission(value = Permission.PROJECT_MANAGE, scope = PROJECT)
  public ResponseEntity<ProjectResponse> rename(@RequestBody ProjectNameRequest body) {
    String name = body.validatedName();
    ConsoleCaller caller = ConsoleContext.require();
    return ResponseEntity.ok()
        .cacheControl(CacheControl.noStore())
        .body(
            ProjectResponse.of(projects.rename(caller.organizationId(), caller.projectId(), name)));
  }
}
