package com.hookrelay.auth.console;

import java.io.Serial;

/**
 * A console handler was reached without a {@link ConsoleAuthentication}: only possible if the
 * console chain were bypassed, so the request fails closed with the console's 401 ({@code
 * ApiExceptionHandler}).
 */
public class ConsoleAuthenticationRequiredException extends RuntimeException {

  @Serial private static final long serialVersionUID = 1L;

  public ConsoleAuthenticationRequiredException() {
    super("The console request is not authenticated");
  }
}
