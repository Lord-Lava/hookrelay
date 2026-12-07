package com.hookrelay.organization.api;

import com.hookrelay.common.DisplayText;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.organization.domain.Organization;

/**
 * The body of {@code POST /v1/console/organizations} and {@code PATCH
 * /v1/console/organizations/{organizationId}} ({@code docs/openapi.yaml} schema {@code
 * OrganizationNameRequest}). It has no organization or project field: the organization a request
 * acts on is only ever the path selector authorized through a membership, and an unknown property
 * in the body is ignored, as on the machine API.
 *
 * @param name the organization name
 */
public record OrganizationNameRequest(String name) {

  /** The fixed detail of a refused name. */
  static final String NAME_DETAIL =
      "name must be 1 to "
          + Organization.MAX_NAME_LENGTH
          + " characters without control characters";

  /**
   * The name trimmed of surrounding white space.
   *
   * @throws InvalidRequestException when it is missing, blank, longer than 120 characters (code
   *     points) or holds a character a displayed name may not hold ({@link DisplayText}: control,
   *     format, private-use or unassigned)
   */
  String validatedName() {
    if (name == null) {
      throw new InvalidRequestException(NAME_DETAIL);
    }
    String trimmed = name.strip();
    int length = trimmed.codePointCount(0, trimmed.length());
    if (length < 1 || length > Organization.MAX_NAME_LENGTH || !DisplayText.displayable(trimmed)) {
      throw new InvalidRequestException(NAME_DETAIL);
    }
    return trimmed;
  }
}
