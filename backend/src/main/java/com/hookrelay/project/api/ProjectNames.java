package com.hookrelay.project.api;

import com.hookrelay.common.DisplayText;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.project.domain.Project;

/** The validation of a project name in a console request body (step A.5 of the auth plan). */
final class ProjectNames {

  /** The fixed detail of a refused name. */
  static final String NAME_DETAIL =
      "name must be 1 to " + Project.MAX_NAME_LENGTH + " characters without control characters";

  private ProjectNames() {}

  /**
   * The name trimmed of surrounding white space.
   *
   * @throws InvalidRequestException when it is missing, blank, longer than 120 characters (code
   *     points) or holds a character a displayed name may not hold ({@link DisplayText}); the
   *     detail never echoes it
   */
  static String validated(String name) {
    if (name == null) {
      throw new InvalidRequestException(NAME_DETAIL);
    }
    String trimmed = name.strip();
    int length = trimmed.codePointCount(0, trimmed.length());
    if (length < 1 || length > Project.MAX_NAME_LENGTH || !DisplayText.displayable(trimmed)) {
      throw new InvalidRequestException(NAME_DETAIL);
    }
    return trimmed;
  }
}
