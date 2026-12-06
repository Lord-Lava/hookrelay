package com.hookrelay.auth;

import com.hookrelay.auth.AdmissionPath.Rejected;
import com.hookrelay.auth.AdmissionPath.Resolved;
import com.hookrelay.common.DatabaseUnavailability;
import com.hookrelay.common.ProblemResponseWriter;
import com.hookrelay.common.logging.LogContext;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsoleProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Default-deny admission (ADR-011, ADR-016). Every request dispatch is filtered: a non-canonical
 * request-target is rejected with 400, and every other request needs a valid {@code X-Api-Key} and
 * a free slot in its project's request allowance before the tenant context is set. No path is
 * exempt: the health probes are served on the private management port (remediation step R6.1,
 * ruling X-07), whose child context does not run this filter. When the key lookup or the allowance
 * update cannot reach the database in time (pool exhausted, database unreachable), the request is
 * answered with a {@code 503} problem and {@code Retry-After} (audit M-32).
 *
 * <p>Every admission decision after path resolution is counted in {@code
 * hookrelay.auth.requests{outcome}} (ADR-022): {@code authenticated}, {@code unauthenticated}
 * (401), {@code rate_limited} (429) and {@code unavailable} (503). Path rejections (400) are not
 * authentication decisions and are not counted.
 *
 * <p>Once the key is authenticated, the project ID is in the MDC ({@code projectId}) until the
 * request ends, also for the 429 and 503 answers of the allowance check, and is removed together
 * with the tenant context.
 *
 * <p>Console paths (step A.2 of {@code docs/AUTH_PLAN.md}, ADR-029). When {@code
 * hookrelay.console.enabled} is true, a request whose resolved path is {@value #CONSOLE_ROOT} or
 * lies under it is not authenticated here: it is passed on without an API-key lookup, rate limiting
 * or tenant context, and Spring Security's console chain decides. It must first be in canonical
 * form as sent: its raw request URI may hold no {@code ;} and no {@code %}, and after the context
 * path it must equal the resolved path, so {@code /v1;x/console/me} or {@code /v1/%63onsole/me} is
 * answered 400 here. With the console disabled a console path is an ordinary path and needs a key.
 * Every machine request starts by clearing {@link ConsoleContext}, so a console caller that a
 * failed cleanup left on the thread is never visible to a machine handler (decision D-A17).
 *
 * <p>Error and async dispatches are not re-filtered ({@link OncePerRequestFilter} defaults): the
 * container's error dispatch must never be turned into a 401, and the tenant context has already
 * been cleared when it runs.
 */
@Slf4j
@Component
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

  /** The root of the console API, authenticated by Spring Security's console chain. */
  static final String CONSOLE_ROOT = "/v1/console";

  private static final String API_KEY_HEADER = "X-Api-Key";
  private static final String NO_STORE = "no-store";
  private static final String RATE_LIMITED_DETAIL = "Project request limit exceeded";

  private final ApiKeyAuthService apiKeyAuthService;
  private final AuthenticationEntryPoint authenticationEntryPoint;
  private final ProjectRateLimiter rateLimiter;
  private final ProblemResponseWriter problemWriter;
  private final boolean consoleEnabled;
  private final Counter authenticated;
  private final Counter unauthenticated;
  private final Counter rateLimited;
  private final Counter unavailable;

  public ApiKeyAuthenticationFilter(
      ApiKeyAuthService apiKeyAuthService,
      AuthenticationEntryPoint authenticationEntryPoint,
      ProjectRateLimiter rateLimiter,
      ProblemResponseWriter problemWriter,
      ConsoleProperties consoleProperties,
      MeterRegistry meterRegistry) {
    this.apiKeyAuthService = apiKeyAuthService;
    this.authenticationEntryPoint = authenticationEntryPoint;
    this.rateLimiter = rateLimiter;
    this.problemWriter = problemWriter;
    this.consoleEnabled = consoleProperties.enabled();
    authenticated = outcome(meterRegistry, "authenticated");
    unauthenticated = outcome(meterRegistry, "unauthenticated");
    rateLimited = outcome(meterRegistry, "rate_limited");
    unavailable = outcome(meterRegistry, "unavailable");
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    switch (AdmissionPath.resolve(request)) {
      case Rejected rejected -> rejectPath(response, rejected.reason().name());
      case Resolved resolved when consoleEnabled && isConsolePath(resolved.path()) ->
          passConsoleRequest(request, response, filterChain, resolved.path());
      case Resolved _ -> authenticate(request, response, filterChain);
    }
  }

  private static boolean isConsolePath(String path) {
    return path.equals(CONSOLE_ROOT) || path.startsWith(CONSOLE_ROOT + "/");
  }

  /**
   * Passes a console request on to Spring Security's console chain, without API-key admission, once
   * its raw request-target is canonical: no {@code ;} or {@code %} anywhere, and the path after the
   * context path byte-equal to the resolved one. {@code AdmissionPath} has already rejected empty
   * and dot segments, also encoded ones.
   */
  private void passConsoleRequest(
      HttpServletRequest request,
      HttpServletResponse response,
      FilterChain filterChain,
      String resolvedPath)
      throws ServletException, IOException {
    String raw = request.getRequestURI();
    String contextPath = request.getContextPath();
    boolean canonical =
        raw.indexOf(';') < 0
            && raw.indexOf('%') < 0
            && raw.startsWith(contextPath)
            && raw.substring(contextPath.length()).equals(resolvedPath);
    if (!canonical) {
      rejectPath(response, "NON_CANONICAL_CONSOLE_PATH");
      return;
    }
    filterChain.doFilter(request, response);
  }

  private static Counter outcome(MeterRegistry meterRegistry, String outcome) {
    return Counter.builder(HookRelayMeters.AUTH_REQUESTS)
        .description("Request admission decisions, by outcome")
        .tag(HookRelayMeters.OUTCOME, outcome)
        .register(meterRegistry);
  }

  /** The 400 of a non-canonical request-target; {@code reason} is a fixed code, safe to log. */
  private void rejectPath(HttpServletResponse response, String reason) throws IOException {
    log.debug("Request rejected before authentication: path {}", reason);
    problemWriter.writePathRejected(response);
  }

  private void authenticate(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    // A machine handler never sees a console caller, even if a cleanup ever failed (D-A17).
    ConsoleContext.clear();
    Optional<ProjectIdentity> identity;
    try {
      identity = apiKeyAuthService.authenticate(request.getHeader(API_KEY_HEADER));
    } catch (DataAccessException | TransactionException failure) {
      rejectDatabaseUnavailable(response, failure);
      return;
    }
    if (identity.isEmpty()) {
      unauthenticated.increment();
      authenticationEntryPoint.commence(request, response);
      return;
    }

    // From here on every line this request logs carries its project (ADR-022).
    MDC.put(LogContext.PROJECT_ID, identity.get().projectId().toString());
    try {
      admit(identity.get(), request, response, filterChain);
    } finally {
      TenantContext.clear();
      MDC.remove(LogContext.PROJECT_ID);
    }
  }

  /** Applies the project's request allowance, then runs the chain in its tenant context. */
  private void admit(
      ProjectIdentity identity,
      HttpServletRequest request,
      HttpServletResponse response,
      FilterChain filterChain)
      throws ServletException, IOException {
    int retryAfter;
    try {
      retryAfter = rateLimiter.acquire(identity.projectId());
    } catch (DataAccessException | TransactionException failure) {
      rejectDatabaseUnavailable(response, failure);
      return;
    }
    if (retryAfter > 0) {
      rateLimited.increment();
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
    authenticated.increment();
    TenantContext.set(identity);
    filterChain.doFilter(request, response);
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
    unavailable.increment();
    Throwable cause = failure.getCause();
    log.warn(
        "Database unavailable during request admission: {} (cause {})",
        failure.getClass().getSimpleName(),
        cause == null ? "none" : cause.getClass().getSimpleName());
    problemWriter.writeServiceUnavailable(response, DatabaseUnavailability.RETRY_AFTER_SECONDS);
  }
}
