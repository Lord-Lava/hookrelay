package com.hookrelay.auth;

import com.hookrelay.common.logging.LogContext;
import com.hookrelay.console.ConsoleContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Clears the request-scoped thread-locals when a request ends, however it ends (decision D-A17,
 * step A.2 of {@code docs/AUTH_PLAN.md}): the console caller ({@link ConsoleContext}), the tenant
 * context ({@link TenantContext}) and the MDC {@code userId}.
 *
 * <p>Spring MVC runs {@code HandlerInterceptor.afterCompletion} only for the interceptors before
 * the one whose {@code preHandle} threw, so clearing there would leave a console caller on the
 * pooled Tomcat thread after a rejected console request, where the next request on that thread
 * could observe it. This filter wraps the whole request instead, for every path, so it also
 * protects a machine request that follows a console request on the same thread. It runs after
 * {@code RequestIdFilter} and before the API-key admission filter and Spring Security's chain
 * ({@code FilterConfiguration}). It lives in {@code auth} because it clears {@code auth} and {@code
 * console} state, which {@code common} must not depend on.
 */
@Component
public class RequestContextCleanupFilter extends OncePerRequestFilter {

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
      throws ServletException, IOException {
    try {
      filterChain.doFilter(request, response);
    } finally {
      ConsoleContext.clear();
      TenantContext.clear();
      MDC.remove(LogContext.USER_ID);
    }
  }
}
