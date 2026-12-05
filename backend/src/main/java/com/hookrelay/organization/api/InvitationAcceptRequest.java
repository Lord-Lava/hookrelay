package com.hookrelay.organization.api;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.organization.application.InvitationTokens;

/**
 * The body of {@code POST /v1/console/invitations/accept} ({@code docs/openapi.yaml} schema {@code
 * InvitationAcceptRequest}): the token the dashboard read from the accept link's fragment. Unknown
 * properties are ignored. {@link #toString()} never shows the token.
 *
 * @param token the invitation token, {@code hri_} and 43 base64url characters
 */
public record InvitationAcceptRequest(String token) {

  /** The fixed detail of a refused token; the value is never echoed. */
  static final String TOKEN_DETAIL = "token must be an invitation token";

  /**
   * The token exactly as sent.
   *
   * @throws InvalidRequestException when it is missing or not of the documented shape
   */
  String validatedToken() {
    if (token == null || !InvitationTokens.FORMAT.matcher(token).matches()) {
      throw new InvalidRequestException(TOKEN_DETAIL);
    }
    return token;
  }

  @Override
  public String toString() {
    return "InvitationAcceptRequest[token=<redacted>]";
  }
}
