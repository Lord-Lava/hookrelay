package com.hookrelay.auth.user;

import java.io.Serial;

/**
 * The token is valid but its user is not {@link UserStatus#ACTIVE} (deletion pending or deleted):
 * answered with the console's 401 problem ({@code ApiExceptionHandler}).
 */
public class ConsoleUserInactiveException extends RuntimeException {

  @Serial private static final long serialVersionUID = 1L;

  public ConsoleUserInactiveException() {
    super("The console user is not active");
  }
}
