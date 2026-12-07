package com.hookrelay.project.application;

import com.hookrelay.console.ConsoleAuditLog;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleMutationGuard;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.project.domain.Environment;
import com.hookrelay.project.domain.Project;
import com.hookrelay.project.repository.ProjectRepository;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;

/**
 * Projects of the console ({@code docs/AUTH_PLAN.md} step A.5, H.1; ADR-031 amendment): list,
 * create, read and rename the projects of an organization the caller is a member of. The
 * organization and the project are always the ones the permission interceptor authorized. Every
 * mutation runs in one transaction whose first lock is the organization's row ({@link
 * ConsoleMutationGuard}: {@code deactivated_at IS NULL FOR NO KEY UPDATE} and the caller's role
 * re-checked), so a deactivation, removal or lowered role that committed after the interceptor's
 * check changes nothing; it then writes exactly one audit row ({@link ConsoleAuditLog}).
 */
public class ProjectService {

  private final ProjectRepository projects;
  private final ConsoleMutationGuard guard;
  private final ConsoleAuditLog audit;
  private final ConsoleProperties properties;

  public ProjectService(
      ProjectRepository projects,
      ConsoleMutationGuard guard,
      ConsoleAuditLog audit,
      ConsoleProperties properties) {
    this.projects = projects;
    this.guard = guard;
    this.audit = audit;
    this.properties = properties;
  }

  /**
   * Creates a project in the authorized organization (H.1). One transaction: the organization lock
   * and the caller's re-checked {@code PROJECT_MANAGE}, then the count against {@code
   * hookrelay.console.projects.max-per-organization}, then {@code INSERT ... ON CONFLICT
   * (organization_id, name, environment) DO NOTHING} with the caller as creator, then {@code
   * PROJECT_CREATED}. Concurrent creations in one organization serialize on its row lock, so the
   * limit holds under concurrency.
   *
   * @param name the validated name (trimmed, 1 to 120 characters, no control characters)
   * @throws ProjectLimitReachedException when the organization holds the most projects allowed
   * @throws ProjectAlreadyExistsException when it has a project of that name and environment
   */
  @Transactional
  public Project create(UUID organizationId, String name, Environment environment) {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(environment, "environment");
    guard.lockActiveOrganization(organizationId);
    if (projects.count(organizationId) >= properties.projects().maxPerOrganization()) {
      throw new ProjectLimitReachedException();
    }
    Project created =
        projects
            .insert(
                UUID.randomUUID(),
                organizationId,
                name,
                environment,
                ConsoleContext.require().userId())
            .orElseThrow(ProjectAlreadyExistsException::new);
    audit.projectCreated(organizationId, created.id());
    return created;
  }

  /**
   * The organization's projects by name, environment and ID, at most {@code
   * hookrelay.console.projects.max-per-organization} (the creation limit, so every project the
   * console created is listed).
   */
  public List<Project> list(UUID organizationId) {
    return projects.list(organizationId, properties.projects().maxPerOrganization());
  }

  /**
   * The authorized project.
   *
   * @throws ProjectNotFoundException when it is not a project of the organization
   */
  public Project get(UUID organizationId, UUID projectId) {
    return projects.find(organizationId, projectId).orElseThrow(ProjectNotFoundException::new);
  }

  /**
   * Renames the authorized project. One transaction kept to the organization lock (with the
   * caller's re-checked {@code PROJECT_MANAGE}), the single {@code UPDATE}, which takes the project
   * row {@code FOR UPDATE} implicitly because {@code name} is in V1's unique index, and one {@code
   * PROJECT_RENAMED} row. The same name again changes and records nothing.
   *
   * @param name the validated name
   * @throws ProjectAlreadyExistsException when another project of the organization has that name in
   *     this project's environment
   * @throws ProjectNotFoundException when the project or its organization is gone, or the caller
   *     was removed, after the permission check
   */
  @Transactional
  public Project rename(UUID organizationId, UUID projectId, String name) {
    Objects.requireNonNull(name, "name");
    guard.lockActiveOrganizationOfProject(projectId);
    Project renamed;
    try {
      renamed = projects.rename(organizationId, projectId, name).orElse(null);
    } catch (DuplicateKeyException taken) {
      // The transaction is rolled back; the unique index is the arbiter under concurrency.
      throw new ProjectAlreadyExistsException();
    }
    if (renamed == null) {
      return get(organizationId, projectId);
    }
    audit.projectRenamed(organizationId, projectId);
    return renamed;
  }
}
