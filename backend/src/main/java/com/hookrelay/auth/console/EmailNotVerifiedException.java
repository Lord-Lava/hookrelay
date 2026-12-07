package com.hookrelay.auth.console;

import java.io.Serial;

/**
 * The console user's stored email is not verified and the route requires it: answered 403 {@code
 * urn:hookrelay:problem:email-not-verified} ({@code ApiExceptionHandler}).
 */
public class EmailNotVerifiedException extends RuntimeException {

  /** The fixed detail. */
  public static final String DETAIL = "Verify your email address to continue.";

  @Serial private static final long serialVersionUID = 1L;

  public EmailNotVerifiedException() {
    super(DETAIL);
  }
}
