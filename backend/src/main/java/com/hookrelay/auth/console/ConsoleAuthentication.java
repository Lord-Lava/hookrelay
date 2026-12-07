package com.hookrelay.auth.console;

import java.io.Serial;
import java.util.List;
import java.util.Objects;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * The authentication of a console request: a validated access token and its {@link
 * ConsolePrincipal}. It grants no authority; what a user may do is decided per request from the
 * database (steps A.3 and later). {@link #getCredentials()} is the token, needed only for the OIDC
 * {@code userinfo} tie-break; {@link #toString()} (inherited) prints credentials as {@code
 * [PROTECTED]}.
 */
public final class ConsoleAuthentication extends AbstractAuthenticationToken {

  @Serial private static final long serialVersionUID = 1L;

  private final ConsolePrincipal principal;
  private final transient Jwt token;

  public ConsoleAuthentication(ConsolePrincipal principal, Jwt token) {
    super(List.of());
    this.principal = Objects.requireNonNull(principal, "principal");
    this.token = Objects.requireNonNull(token, "token");
    setAuthenticated(true);
  }

  @Override
  public ConsolePrincipal getPrincipal() {
    return principal;
  }

  @Override
  public Jwt getCredentials() {
    return token;
  }

  @Override
  public String getName() {
    return principal.subject();
  }

  /** The raw access token; never log it. */
  public String tokenValue() {
    return token.getTokenValue();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof ConsoleAuthentication that
        && super.equals(that)
        && principal.equals(that.principal);
  }

  @Override
  public int hashCode() {
    return 31 * super.hashCode() + principal.hashCode();
  }
}
