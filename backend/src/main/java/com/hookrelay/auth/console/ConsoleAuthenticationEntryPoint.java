package com.hookrelay.auth.console;

import com.hookrelay.common.LogThrottle;
import com.hookrelay.common.ProblemResponseWriter;
import com.hookrelay.common.ProblemTypes;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.security.web.AuthenticationEntryPoint;

/**
 * The console's 401 (step A.2 of {@code docs/AUTH_PLAN.md}, H.4): type {@code
 * urn:hookrelay:problem:console-authentication-required}, title {@code Unauthorized}, detail
 * {@value #DETAIL}, {@code WWW-Authenticate: Bearer realm="hookrelay-console"} with {@code
 * error="invalid_token"} when a bearer token was presented (RFC 6750 section 3), and {@code
 * Cache-Control: no-store}. Spring Security's {@code AuthenticationEntryPoint}, used by the console
 * chain for a missing token and as the failure handler of a rejected or unusable one.
 *
 * <p>The detail never names the failed check. The log line does, with the exception class and the
 * failed validators' descriptions (they name claims, never values), at most once per {@value
 * #LOG_INTERVAL_SECONDS} seconds with the count of rejections held back; the token is never logged.
 */
public class ConsoleAuthenticationEntryPoint implements AuthenticationEntryPoint {

  /** The challenge without an error: no bearer token was presented. */
  public static final String CHALLENGE = "Bearer realm=\"hookrelay-console\"";

  /** The challenge for a presented token that was rejected or could not be used. */
  public static final String INVALID_TOKEN_CHALLENGE = CHALLENGE + ", error=\"invalid_token\"";

  /** The fixed detail of every console 401. */
  public static final String DETAIL = "A valid bearer token is required.";

  static final int LOG_INTERVAL_SECONDS = 10;

  private static final Logger LOG = LoggerFactory.getLogger(ConsoleAuthenticationEntryPoint.class);

  private final ProblemResponseWriter problemWriter;
  private final ConsoleRequestMetrics metrics;
  private final LogThrottle rejectionLog =
      new LogThrottle(Duration.ofSeconds(LOG_INTERVAL_SECONDS), System::nanoTime);

  public ConsoleAuthenticationEntryPoint(
      ProblemResponseWriter problemWriter, ConsoleRequestMetrics metrics) {
    this.problemWriter = problemWriter;
    this.metrics = metrics;
  }

  @Override
  public void commence(
      HttpServletRequest request,
      HttpServletResponse response,
      AuthenticationException authException)
      throws IOException {
    metrics.unauthenticated();
    boolean tokenPresented = tokenPresented(authException);
    if (tokenPresented) {
      logRejection(authException);
    } else {
      LOG.debug("Console request without a bearer token");
    }
    problemWriter.write(
        response,
        HttpStatus.UNAUTHORIZED,
        ProblemTypes.CONSOLE_AUTHENTICATION_REQUIRED,
        DETAIL,
        Map.of(
            HttpHeaders.WWW_AUTHENTICATE,
            tokenPresented ? INVALID_TOKEN_CHALLENGE : CHALLENGE,
            HttpHeaders.CACHE_CONTROL,
            "no-store"));
  }

  /**
   * A rejected token ({@link OAuth2AuthenticationException}, also a malformed {@code Authorization:
   * Bearer} header) or one that could not be checked ({@link AuthenticationServiceException}, for
   * example an unreachable JWKS endpoint); anything else means no bearer token reached the chain.
   */
  private static boolean tokenPresented(AuthenticationException exception) {
    return exception instanceof OAuth2AuthenticationException
        || exception instanceof AuthenticationServiceException;
  }

  private void logRejection(AuthenticationException exception) {
    long heldBack = rejectionLog.tryPass();
    if (heldBack == LogThrottle.HELD_BACK) {
      return;
    }
    Throwable cause = exception.getCause();
    LOG.info(
        "Console bearer token rejected: {} (cause {}, failed checks {}); {} similar rejections"
            + " held back",
        exception.getClass().getSimpleName(),
        cause == null ? "none" : cause.getClass().getSimpleName(),
        failedChecks(cause),
        heldBack);
  }

  private static List<String> failedChecks(Throwable cause) {
    if (cause instanceof JwtValidationException validation) {
      return validation.getErrors().stream().map(OAuth2Error::getDescription).toList();
    }
    return List.of();
  }
}
