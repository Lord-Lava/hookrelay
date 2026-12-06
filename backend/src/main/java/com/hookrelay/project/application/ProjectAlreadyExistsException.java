package com.hookrelay.project.application;

import java.io.Serial;

/**
 * The organization already has a project with this name in this environment ({@code
 * docs/AUTH_PLAN.md} step A.5, H.1; V1's {@code UNIQUE (organization_id, name, environment)}): 409
 * {@code about:blank} with the fixed detail {@value #DETAIL} ({@code ApiExceptionHandler}), which
 * does not echo the name.
 */
public class ProjectAlreadyExistsException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "A project with this name and environment already exists";

  @Serial private static final long serialVersionUID = 1L;

  public ProjectAlreadyExistsException() {
    super(DETAIL);
  }
}
