package com.hookrelay.config;

import com.hookrelay.common.ProblemResponseWriter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.web.firewall.RequestRejectedException;
import org.springframework.security.web.firewall.RequestRejectedHandler;

/**
 * Answers every request Spring Security's {@code StrictHttpFirewall} rejects with the existing
 * {@code 400} path problem (decision D-A16, ADR-029): detail {@value
 * ProblemResponseWriter#PATH_REJECTED_DETAIL} and {@code Cache-Control: no-store}, the body of the
 * admission filter's own path rejection, never Spring Security's empty 400.
 *
 * <p>The firewall stays at its defaults for every request, whichever filter chain matches and also
 * with the console disabled: a {@code ;} path parameter, an encoded {@code %}, {@code .} or {@code
 * ;}, a line or paragraph separator, an HTTP method outside {@code DELETE, GET, HEAD, OPTIONS,
 * PATCH, POST, PUT}, and a header name, header value or parameter name with a control character
 * that the request's handling reads. The exception's message can echo the rejected URL or header
 * value, so it is never logged or sent; the log names the exception class only. Always present
 * ({@link SecurityConfiguration}), so its name carries no "console".
 */
public class PathRejectedRequestHandler implements RequestRejectedHandler {

  private static final Logger LOG = LoggerFactory.getLogger(PathRejectedRequestHandler.class);

  private final ProblemResponseWriter problemWriter;

  public PathRejectedRequestHandler(ProblemResponseWriter problemWriter) {
    this.problemWriter = problemWriter;
  }

  @Override
  public void handle(
      HttpServletRequest request,
      HttpServletResponse response,
      RequestRejectedException requestRejectedException)
      throws IOException {
    LOG.debug(
        "Request rejected by the HTTP firewall: {}",
        requestRejectedException.getClass().getSimpleName());
    if (response.isCommitted()) {
      return;
    }
    response.resetBuffer();
    problemWriter.writePathRejected(response);
  }
}
