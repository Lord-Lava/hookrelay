package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * The project of a project-scoped console route does not exist, belongs to a deactivated
 * organization, or the caller is not a member of its organization ({@code docs/AUTH_PLAN.md}
 * Section 5.6): 404 {@code about:blank} with the fixed detail {@value #DETAIL} ({@code
 * ApiExceptionHandler}). Project routes join with step A.5.
 */
public class ProjectNotFoundException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Project not found";

  @Serial private static final long serialVersionUID = 1L;

  public ProjectNotFoundException() {
    super(DETAIL);
  }
}
