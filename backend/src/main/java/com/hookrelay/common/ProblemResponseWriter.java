package com.hookrelay.common;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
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
 * ApiExceptionHandler}), built by {@link Problems}: {@code type} {@code about:blank} (or a typed
 * {@link ProblemTypes} URN), {@code title} the status reason phrase, {@code status}, {@code detail}
 * and a {@code timestamp} property. It is serialized with Spring Boot's auto-configured mapper,
 * which registers Spring's {@code ProblemDetail} mixin, so {@code timestamp} is a top-level member
 * rather than nested under {@code properties}.
 */
@Component
public class ProblemResponseWriter {

  /**
   * Detail of the 400 for a request-target that is not canonical: the admission filter's path
   * rejection (ADR-016), the console paths' raw-URI check and every rejection of Spring Security's
   * {@code StrictHttpFirewall} (decision D-A16, ADR-029) share it.
   */
  public static final String PATH_REJECTED_DETAIL = "Request path is not acceptable";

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
    write(response, Problems.of(status, detail), headers);
  }

  /**
   * As {@link #write(HttpServletResponse, HttpStatus, String, Map)} with a typed {@code type}
   * ({@link ProblemTypes}).
   */
  public void write(
      HttpServletResponse response,
      HttpStatus status,
      URI type,
      String detail,
      Map<String, String> headers)
      throws IOException {
    write(response, Problems.of(status, type, detail), headers);
  }

  /**
   * Writes the {@code 400} of a request-target that is not canonical: detail {@value
   * #PATH_REJECTED_DETAIL} and {@code Cache-Control: no-store}, the {@code PathRejected} problem of
   * {@code docs/openapi.yaml}.
   *
   * @param response a response that is not yet committed
   * @throws IOException if the body cannot be written
   */
  public void writePathRejected(HttpServletResponse response) throws IOException {
    write(
        response,
        HttpStatus.BAD_REQUEST,
        PATH_REJECTED_DETAIL,
        Map.of(HttpHeaders.CACHE_CONTROL, NO_STORE));
  }

  private void write(
      HttpServletResponse response, ProblemDetail problem, Map<String, String> headers)
      throws IOException {
    response.setStatus(problem.getStatus());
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
