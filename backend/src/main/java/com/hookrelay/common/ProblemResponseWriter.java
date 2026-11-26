package com.hookrelay.common;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes RFC 9457 problem responses from servlet filters, outside Spring MVC.
 *
 * <p>The body has the same shape as the controller path's {@code ProblemDetail} responses ({@code
 * ApiExceptionHandler}), built by {@link Problems}: {@code type} {@code about:blank}, {@code title}
 * the status reason phrase, {@code status}, {@code detail} and a {@code timestamp} property. It is
 * serialized with Spring Boot's auto-configured mapper, which registers Spring's {@code
 * ProblemDetail} mixin, so {@code timestamp} is a top-level member rather than nested under {@code
 * properties}.
 */
@Component
public class ProblemResponseWriter {

  private static final String NO_STORE = "no-store";

  private final ObjectMapper objectMapper;

  public ProblemResponseWriter(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  /**
   * Sets the status, the given headers and {@code application/problem+json}, then writes the body.
   *
   * @param response a response that is not yet committed
   * @param status the response status
   * @param detail a client-safe explanation; never include secrets, keys or raw request data
   * @param headers additional response headers, set before the body is written
   * @throws IOException if the body cannot be written
   */
  public void write(
      HttpServletResponse response, HttpStatus status, String detail, Map<String, String> headers)
      throws IOException {
    ProblemDetail problem = Problems.of(status, detail);
    response.setStatus(status.value());
    headers.forEach(response::setHeader);
    response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
    objectMapper.writeValue(response.getOutputStream(), problem);
  }

  /**
   * Writes the {@code 503} for a temporary database unavailability ({@link
   * DatabaseUnavailability}): detail {@value DatabaseUnavailability#DETAIL}, {@code Retry-After}
   * and {@code Cache-Control: no-store}, the same response {@code ApiExceptionHandler} gives on the
   * controller path.
   *
   * @param response a response that is not yet committed
   * @param retryAfterSeconds the {@code Retry-After} value in seconds
   * @throws IOException if the body cannot be written
   */
  public void writeServiceUnavailable(HttpServletResponse response, int retryAfterSeconds)
      throws IOException {
    write(
        response,
        HttpStatus.SERVICE_UNAVAILABLE,
        DatabaseUnavailability.DETAIL,
        Map.of(
            HttpHeaders.RETRY_AFTER,
            String.valueOf(retryAfterSeconds),
            HttpHeaders.CACHE_CONTROL,
            NO_STORE));
  }
}
