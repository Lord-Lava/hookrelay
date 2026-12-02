package com.hookrelay.auth;

import com.hookrelay.common.ProblemResponseWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Answers a request without a valid project API key with a 401 problem response that carries an RFC
 * 9110 challenge ({@code WWW-Authenticate}) and {@code Cache-Control: no-store}.
 */
@Component
public class ApiKeyAuthenticationEntryPoint implements AuthenticationEntryPoint {

  /** The {@code WWW-Authenticate} challenge for the {@code X-Api-Key} scheme. */
  public static final String CHALLENGE = "ApiKey realm=\"hookrelay\"";

  private static final String UNAUTHORIZED_DETAIL = "A valid X-Api-Key header is required.";
  private static final Map<String, String> CHALLENGE_HEADERS =
      Map.of(HttpHeaders.WWW_AUTHENTICATE, CHALLENGE, HttpHeaders.CACHE_CONTROL, "no-store");

  private final ProblemResponseWriter problemWriter;

  public ApiKeyAuthenticationEntryPoint(ProblemResponseWriter problemWriter) {
    this.problemWriter = problemWriter;
  }

  @Override
  public void commence(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    problemWriter.write(response, HttpStatus.UNAUTHORIZED, UNAUTHORIZED_DETAIL, CHALLENGE_HEADERS);
  }
}
