package com.hookrelay.project.application;

import java.io.Serial;

/**
 * The project of a project-scoped console route does not exist, belongs to another organization or
 * a deactivated one, or the caller is not a member of its organization ({@code docs/AUTH_PLAN.md}
 * Section 5.6): 404 {@code about:blank} with the fixed detail {@value #DETAIL} ({@code
 * ApiExceptionHandler}). Thrown by the permission interceptor's membership lookup, by the mutation
 * guard's re-check under the organization lock and by {@code ProjectService} (step A.5, which moved
 * it here from {@code organization}).
 */
public class ProjectNotFoundException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Project not found";

  @Serial private static final long serialVersionUID = 1L;

  public ProjectNotFoundException() {
    super(DETAIL);
  }
}
