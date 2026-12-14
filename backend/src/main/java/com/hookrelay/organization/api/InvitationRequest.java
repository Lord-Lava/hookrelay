package com.hookrelay.organization.api;

import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.console.Role;
import com.hookrelay.notification.domain.EmailAddresses;
import com.hookrelay.organization.domain.Invitation;
import java.util.Locale;

/**
 * The body of {@code POST /v1/console/organizations/{organizationId}/invitations} ({@code
 * docs/openapi.yaml} schema {@code InvitationRequest}). It has no organization field: the
 * organization is the authorized path selector. Unknown properties are ignored.
 *
 * @param email the address to invite
 * @param role the role the invitation grants: {@code owner}, {@code admin}, {@code developer} or
 *     {@code viewer}
 */
public record InvitationRequest(String email, String role) {

  /** The fixed detail of a refused address. */
  static final String EMAIL_DETAIL =
      "email must be "
          + Invitation.MIN_EMAIL_LENGTH
          + " to "
          + Invitation.MAX_EMAIL_LENGTH
          + " printable ASCII characters with exactly one @ that is neither first nor last, and"
          + " none of "
          + EmailAddresses.STRUCTURAL;

  /**
   * The address trimmed and in lower case: the subset of an RFC 5322 addr-spec the console accepts,
   * printable ASCII without white space, exactly one {@code @} with characters on both sides, and
   * none of the header characters of {@link EmailAddresses} (review M1: such an address could not
   * be mailed, so it is refused here with a 400 instead of failing the request later).
   *
   * @throws InvalidRequestException otherwise, with a detail that does not echo the value
   */
  String validatedEmail() {
    if (email == null) {
      throw new InvalidRequestException(EMAIL_DETAIL);
    }
    String trimmed = email.strip();
    int at = trimmed.indexOf('@');
    if (trimmed.length() < Invitation.MIN_EMAIL_LENGTH
        || trimmed.length() > Invitation.MAX_EMAIL_LENGTH
        || !trimmed.chars().allMatch(InvitationRequest::printableAscii)
        || at <= 0
        || at != trimmed.lastIndexOf('@')
        || at == trimmed.length() - 1
        || !EmailAddresses.isValid(trimmed)) {
      throw new InvalidRequestException(EMAIL_DETAIL);
    }
    return trimmed.toLowerCase(Locale.ROOT);
  }

  /**
   * The requested role.
   *
   * @throws InvalidRequestException for anything but one of the four lower-case names
   */
  Role validatedRole() {
    return Role.parse(role)
        .orElseThrow(() -> new InvalidRequestException(MemberRoleRequest.ROLE_DETAIL));
  }

  /** A character of {@code !} to {@code ~}: printable ASCII, no white space, no control. */
  private static boolean printableAscii(int character) {
    return character > ' ' && character <= '~';
  }
}
