package com.hookrelay.auth;

import com.hookrelay.auth.AdmissionPath.Rejected;
import com.hookrelay.auth.AdmissionPath.Resolved;
import com.hookrelay.common.DatabaseUnavailability;
import com.hookrelay.common.ProblemResponseWriter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Default-deny admission (ADR-011, ADR-016). Every request dispatch is filtered: a non-canonical
 * request-target is rejected with 400, {@code GET}/{@code HEAD} on the three health probe paths
 * passes without credentials, and every other request needs a valid {@code X-Api-Key} and a free
 * slot in its project's request allowance before the tenant context is set. When the key lookup or
 * the allowance update cannot reach the database in time (pool exhausted, database unreachable),
 * the request is answered with a {@code 503} problem and {@code Retry-After} (audit M-32).
 *
 * <p>Error and async dispatches are not re-filtered ({@link OncePerRequestFilter} defaults): the
 * container's error dispatch must never be turned into a 401, and the tenant context has already
 * been cleared when it runs.
 */
@Slf4j
@Component
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

  private static final String API_KEY_HEADER = "X-Api-Key";
  private static final String NO_STORE = "no-store";
  private static final String PATH_REJECTED_DETAIL = "Request path is not acceptable";
  private static final String RATE_LIMITED_DETAIL = "Project request limit exceeded";

  private final ApiKeyAuthService apiKeyAuthService;
  private final AuthenticationEntryPoint authenticationEntryPoint;
  private final ProjectRateLimiter rateLimiter;
  private final ProblemResponseWriter problemWriter;

  public ApiKeyAuthenticationFilter(
      ApiKeyAuthService apiKeyAuthService,
      AuthenticationEntryPoint authenticationEntryPoint,
      ProjectRateLimiter rateLimiter,
      ProblemResponseWriter problemWriter) {
    this.apiKeyAuthService = apiKeyAuthService;
    this.authenticationEntryPoint = authenticationEntryPoint;
    this.rateLimiter = rateLimiter;
    this.problemWriter = problemWriter;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    switch (AdmissionPath.resolve(request)) {
      case Rejected rejected -> rejectPath(response, rejected);
      case Resolved resolved
          when AdmissionPath.isUnauthenticatedProbe(request.getMethod(), resolved.path()) ->
          filterChain.doFilter(request, response);
      case Resolved _ -> authenticate(request, response, filterChain);
    }
  }

  private void rejectPath(HttpServletResponse response, Rejected rejected) throws IOException {
    log.debug("Request rejected before authentication: path {}", rejected.reason());
    problemWriter.write(
        response,
        HttpStatus.BAD_REQUEST,
        PATH_REJECTED_DETAIL,
        Map.of(HttpHeaders.CACHE_CONTROL, NO_STORE));
  }

  private void authenticate(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    Optional<ProjectIdentity> identity;
    try {
      identity = apiKeyAuthService.authenticate(request.getHeader(API_KEY_HEADER));
    } catch (DataAccessException | TransactionException failure) {
      rejectDatabaseUnavailable(response, failure);
      return;
    }
    if (identity.isEmpty()) {
      authenticationEntryPoint.commence(request, response);
      return;
    }

    int retryAfter;
    try {
      retryAfter = rateLimiter.acquire(identity.get().projectId());
    } catch (DataAccessException | TransactionException failure) {
      rejectDatabaseUnavailable(response, failure);
      return;
    }
    if (retryAfter > 0) {
      problemWriter.write(
          response,
          HttpStatus.TOO_MANY_REQUESTS,
          RATE_LIMITED_DETAIL,
          Map.of(
              HttpHeaders.RETRY_AFTER,
              Integer.toString(retryAfter),
              HttpHeaders.CACHE_CONTROL,
              NO_STORE));
      return;
    }
    TenantContext.set(identity.get());
    try {
      filterChain.doFilter(request, response);
    } finally {
      TenantContext.clear();
    }
  }

  /**
   * Answers a temporary database unavailability (pool exhausted, database unreachable) with a fast
   * {@code 503}, {@code Retry-After} and {@code Cache-Control: no-store} instead of letting the
   * exception escape the filter chain as a generic 500 (audit M-32). Any other database failure is
   * rethrown unchanged. The log names exception classes only: messages can carry SQL text.
   */
  private void rejectDatabaseUnavailable(HttpServletResponse response, RuntimeException failure)
      throws IOException {
    if (!DatabaseUnavailability.isTemporary(failure)) {
      throw failure;
    }
    Throwable cause = failure.getCause();
    log.warn(
        "Database unavailable during request admission: {} (cause {})",
        failure.getClass().getSimpleName(),
        cause == null ? "none" : cause.getClass().getSimpleName());
    problemWriter.writeServiceUnavailable(response, DatabaseUnavailability.RETRY_AFTER_SECONDS);
  }
}
