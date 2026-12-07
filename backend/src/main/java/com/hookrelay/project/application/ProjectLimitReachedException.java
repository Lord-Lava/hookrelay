package com.hookrelay.project.application;

import java.io.Serial;

/**
 * The organization already holds {@code hookrelay.console.projects.max-per-organization} projects
 * ({@code docs/AUTH_PLAN.md} step A.5, H.1): 409 {@code about:blank} with the fixed detail {@value
 * #DETAIL} ({@code ApiExceptionHandler}).
 */
public class ProjectLimitReachedException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Project limit reached";

  @Serial private static final long serialVersionUID = 1L;

  public ProjectLimitReachedException() {
    super(DETAIL);
  }
}
