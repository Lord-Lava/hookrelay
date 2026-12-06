package com.hookrelay.auth.console;

import com.hookrelay.auth.user.ConsoleUserInactiveException;
import com.hookrelay.auth.user.User;
import com.hookrelay.auth.user.UserProvisioningService;
import com.hookrelay.common.logging.LogContext;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Resolves the console request's user and applies the console's per-user checks before any console
 * handler runs (step A.2 of {@code docs/AUTH_PLAN.md}, H.3 and H.5), on every {@code /v1/console}
 * request ({@code ConsoleWebConfiguration}).
 *
 * <ol>
 *   <li>The user of the validated token is resolved or provisioned ({@link
 *       UserProvisioningService}); a user who is not active is refused with the console's 401.
 *   <li>The request is charged once to the user's request window ({@link ConsoleRateLimiter}, step
 *       A.8); beyond it, 429 {@code console-rate-limited} with {@code Retry-After}. The check runs
 *       before the verified-email rule and the permission interceptor, so every request of the user
 *       counts, and before any context is set, so a 429 leaves nothing on the thread. A database
 *       failure of the limiter is a 503, never an admission.
 *   <li>Unless the handler is annotated {@link AllowUnverifiedEmail}, the user's stored,
 *       authoritative verification flag must be true (a token's cached {@code email_verified} claim
 *       cannot pass on its own); otherwise 403 {@code email-not-verified}. This applies to any
 *       handler, also the resource handler that answers an unknown console path.
 *   <li>Only when every check passed are {@link ConsoleContext} and MDC {@code userId} set. Nothing
 *       is cleared here: {@code RequestContextCleanupFilter} clears both for every request, because
 *       {@code afterCompletion} is skipped for an interceptor whose {@code preHandle} threw
 *       (decision D-A17).
 * </ol>
 */
public class ConsoleUserInterceptor implements HandlerInterceptor {

  private final UserProvisioningService users;
  private final ConsoleRateLimiter rateLimiter;
  private final ConsoleRequestMetrics metrics;

  public ConsoleUserInterceptor(
      UserProvisioningService users,
      ConsoleRateLimiter rateLimiter,
      ConsoleRequestMetrics metrics) {
    this.users = users;
    this.rateLimiter = rateLimiter;
    this.metrics = metrics;
  }

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (!(authentication instanceof ConsoleAuthentication console)) {
      metrics.unauthenticated();
      throw new ConsoleAuthenticationRequiredException();
    }
    User user;
    try {
      user = users.resolve(console.getPrincipal(), console.tokenValue());
    } catch (ConsoleUserInactiveException inactive) {
      metrics.unauthenticated();
      throw inactive;
    }
    try {
      rateLimiter.acquire(user.id());
    } catch (ConsoleRateLimitedException limited) {
      metrics.rateLimited();
      throw limited;
    }
    if (!user.emailVerified() && !allowsUnverifiedEmail(handler)) {
      metrics.emailUnverified();
      throw new EmailNotVerifiedException();
    }
    metrics.authenticated();
    ConsoleContext.set(new ConsoleCaller(user.id(), user.subject(), user.emailVerified()));
    MDC.put(LogContext.USER_ID, user.id().toString());
    return true;
  }

  private static boolean allowsUnverifiedEmail(Object handler) {
    return handler instanceof HandlerMethod method
        && method.hasMethodAnnotation(AllowUnverifiedEmail.class);
  }
}
