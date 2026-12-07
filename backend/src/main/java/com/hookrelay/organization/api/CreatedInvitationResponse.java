package com.hookrelay.organization.api;

/**
 * The answer to an invitation's creation ({@code docs/openapi.yaml} schema {@code
 * CreatedInvitation}): the only response that ever contains the token, inside {@code acceptUrl}'s
 * fragment. {@link #toString()} never shows the link.
 *
 * @param invitation the new invitation
 * @param acceptUrl the dashboard's accept page, {@code
 *     <dashboard>/invitations/accept#token=hri_...}
 */
public record CreatedInvitationResponse(InvitationResponse invitation, String acceptUrl) {

  @Override
  public String toString() {
    return "CreatedInvitationResponse[invitation=" + invitation.id() + ", acceptUrl=<redacted>]";
  }
}
