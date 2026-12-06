package com.hookrelay.project.api;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.project.domain.Environment;

/**
 * The body of {@code POST /v1/console/organizations/{organizationId}/projects} ({@code
 * docs/openapi.yaml} schema {@code ProjectCreateRequest}). It has no organization field: the
 * organization is only ever the path selector authorized through a membership, and an unknown
 * property in the body is ignored, as on the machine API.
 *
 * @param name the project name
 * @param environment {@code development}, {@code staging} or {@code production}
 */
public record ProjectCreateRequest(String name, String environment) {

  /** The fixed detail of a refused environment. */
  static final String ENVIRONMENT_DETAIL =
      "environment must be one of development, staging, production";

  /** The name trimmed; see {@link ProjectNames#validated}. */
  String validatedName() {
    return ProjectNames.validated(name);
  }

  /**
   * The environment, spelled exactly in lower case.
   *
   * @throws InvalidRequestException for anything else; the detail never echoes it
   */
  Environment validatedEnvironment() {
    return Environment.parse(environment)
        .orElseThrow(() -> new InvalidRequestException(ENVIRONMENT_DETAIL));
  }
}
