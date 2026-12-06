package com.hookrelay.auth.console;

import com.hookrelay.common.ProblemResponseWriter;
import com.hookrelay.common.ProblemTypes;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;

/**
 * A 403 problem {@code urn:hookrelay:problem:insufficient-role} with {@code Cache-Control:
 * no-store}, should Spring Security itself ever deny a console request (step A.2 of {@code
 * docs/AUTH_PLAN.md}). The console chain grants no authority and only requires authentication, so
 * this does not happen today; role decisions are step A.3's interceptor.
 */
public class ConsoleAccessDeniedHandler implements AccessDeniedHandler {

  /** The fixed detail. */
  public static final String DETAIL = "Your role does not allow this action.";

  private final ProblemResponseWriter problemWriter;

  public ConsoleAccessDeniedHandler(ProblemResponseWriter problemWriter) {
    this.problemWriter = problemWriter;
  }

  @Override
  public void handle(
      HttpServletRequest request,
      HttpServletResponse response,
      AccessDeniedException accessDeniedException)
      throws IOException {
    problemWriter.write(
        response,
        HttpStatus.FORBIDDEN,
        ProblemTypes.INSUFFICIENT_ROLE,
        DETAIL,
        Map.of(HttpHeaders.CACHE_CONTROL, "no-store"));
  }
}
