package com.hookrelay.organization.application;

import java.io.Serial;

/**
 * An invitation to an address whose verified, confirmed account is being deleted ({@code
 * docs/AUTH_PLAN.md} step A.4, H.1 "Address serialization"; the deletion is step A.7). Once the
 * deletion is finalized the address can be invited again. Answered 409 {@code
 * urn:hookrelay:problem:invitation-address-unavailable} with the generic detail {@value #DETAIL},
 * which says nothing about the account ({@code ApiExceptionHandler}).
 */
public class InvitationAddressUnavailableException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Invitation cannot be created for this address.";

  @Serial private static final long serialVersionUID = 1L;

  public InvitationAddressUnavailableException() {
    super(DETAIL);
  }
}
