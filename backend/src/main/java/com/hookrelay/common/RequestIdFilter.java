package com.hookrelay.common;

import com.hookrelay.common.logging.LogContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * The request correlation identifier (remediation step R6.2, ADR-022). A client's {@value #HEADER}
 * is kept when it matches {@code [A-Za-z0-9._:-]{1,64}}; any other value, or none, is replaced by a
 * random UUID. The identifier is put in the MDC as {@code requestId} for every line the request
 * logs and is set on the response before the rest of the chain runs, so every answer carries it,
 * including the 400, 401, 413, 429 and 503 problems the admission filters write. The filter runs
 * before authentication (ADR-016 order) and removes the key when the request ends.
 *
 * <p>A rejected client value is never logged or echoed: it is untrusted input of arbitrary content.
 */
@Component
public class RequestIdFilter extends OncePerRequestFilter {

  /** The request and response header that carries the identifier. */
  public static final String HEADER = "X-Request-Id";

  private static final Pattern ACCEPTED = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    String requestId = requestId(request.getHeader(HEADER));
    response.setHeader(HEADER, requestId);
    MDC.put(LogContext.REQUEST_ID, requestId);
    try {
      filterChain.doFilter(request, response);
    } finally {
      MDC.remove(LogContext.REQUEST_ID);
    }
  }

  /** The client's identifier when it is acceptable, otherwise a new random UUID. */
  static String requestId(String header) {
    return header != null && ACCEPTED.matcher(header).matches()
        ? header
        : UUID.randomUUID().toString();
  }
}
