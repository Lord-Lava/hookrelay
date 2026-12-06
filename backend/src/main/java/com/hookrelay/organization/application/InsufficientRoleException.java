package com.hookrelay.organization.application;

import com.hookrelay.auth.console.ConsoleAccessDeniedHandler;
import java.io.Serial;

/**
 * The caller is a member, but its role does not allow the action: the route's permission, {@code
 * MEMBER_MANAGE} with the rank rule, or the self rule ({@code docs/AUTH_PLAN.md} Section 6.2, step
 * A.3). Answered 403 {@code urn:hookrelay:problem:insufficient-role} with the fixed detail {@value
 * #DETAIL}, the detail of Spring Security's console access-denied handler ({@code
 * ApiExceptionHandler}).
 */
public class InsufficientRoleException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = ConsoleAccessDeniedHandler.DETAIL;

  @Serial private static final long serialVersionUID = 1L;

  public InsufficientRoleException() {
    super(DETAIL);
  }
}
