package com.hookrelay.project.api;

/**
 * The body of {@code PATCH /v1/console/projects/{projectId}} ({@code docs/openapi.yaml} schema
 * {@code ProjectNameRequest}): the new name only. The environment cannot change, and a project or
 * organization ID or any other property in the body is ignored.
 *
 * @param name the project name
 */
public record ProjectNameRequest(String name) {

  /** The name trimmed; see {@link ProjectNames#validated}. */
  String validatedName() {
    return ProjectNames.validated(name);
  }
}
