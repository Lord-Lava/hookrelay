package com.hookrelay.auth.apikey.api;

import com.hookrelay.auth.apikey.ApiKey;
import com.hookrelay.common.DisplayText;
import com.hookrelay.common.InvalidRequestException;

/**
 * The body of {@code POST /v1/console/projects/{projectId}/api-keys} ({@code docs/openapi.yaml}
 * schema {@code ApiKeyRequest}): the key's name only. The project is always the path's; a project
 * or organization ID or any other property in the body is ignored.
 *
 * @param name the key's name
 */
public record ApiKeyRequest(String name) {

  /** The fixed detail of a refused name. */
  static final String NAME_DETAIL =
      "name must be 1 to " + ApiKey.MAX_NAME_LENGTH + " characters without control characters";

  /**
   * The name trimmed of surrounding white space.
   *
   * @throws InvalidRequestException when it is missing, blank, longer than 80 characters (code
   *     points) or holds a character a displayed name may not hold ({@link DisplayText}); the
   *     detail never echoes it
   */
  String validatedName() {
    if (name == null) {
      throw new InvalidRequestException(NAME_DETAIL);
    }
    String trimmed = name.strip();
    int length = trimmed.codePointCount(0, trimmed.length());
    if (length < 1 || length > ApiKey.MAX_NAME_LENGTH || !DisplayText.displayable(trimmed)) {
      throw new InvalidRequestException(NAME_DETAIL);
    }
    return trimmed;
  }
}
