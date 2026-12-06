package com.hookrelay.auth.console;

import com.hookrelay.auth.TenantContext;
import com.hookrelay.common.logging.LogContext;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.ConsolePermission.Scope;
import jakarta.servlet.Filter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.MDC;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Test-only routes and probes for the console tests (step A.2 of {@code docs/AUTH_PLAN.md}). The
 * console routes carry {@link ConsolePermission} with the {@code AUTHENTICATED} scope, because a
 * console handler without it stops start-up (step A.3, default deny). Imported explicitly; a
 * {@code @TestConfiguration} and its nested classes are excluded from component scanning, so no
 * other context sees them. The nested controllers are registered as member classes of this
 * configuration when it is imported.
 *
 * <ul>
 *   <li>{@code GET /v1/console/test/verified}: a console route without {@link
 *       AllowUnverifiedEmail}, so it requires a verified email; answers the caller.
 *   <li>{@code DELETE /v1/console/test/no-content}: a console route answering 204.
 *   <li>{@code GET /v1/test/context-probe}: a machine route (API key) answering what its handler
 *       sees of the console caller, the tenant and MDC {@code userId}.
 *   <li>{@link #atRequestStart()}: what a filter between the cleanup filter and the admission
 *       filter saw at the start of the latest request, before anything of that request set a
 *       context.
 * </ul>
 */
@TestConfiguration(proxyBeanMethods = false)
public class ConsoleTestRoutes {

  private static final AtomicReference<Map<String, Object>> AT_REQUEST_START =
      new AtomicReference<>(Map.of());

  /** The thread-local state the probe filter saw when the latest request started. */
  public static Map<String, Object> atRequestStart() {
    return AT_REQUEST_START.get();
  }

  /** Records the request-start state; after the cleanup filter, before the admission filter. */
  @Bean
  FilterRegistrationBean<Filter> requestStartProbe() {
    FilterRegistrationBean<Filter> registration =
        new FilterRegistrationBean<>((request, response, chain) -> {
          AT_REQUEST_START.set(state());
          chain.doFilter(request, response);
        });
    registration.addUrlPatterns("/*");
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 7);
    return registration;
  }

  /**
   * The console caller, the tenant, MDC {@code userId} and the thread's name, on this thread now.
   */
  static Map<String, Object> state() {
    Map<String, Object> state = new LinkedHashMap<>();
    Optional<ConsoleCaller> caller = ConsoleContext.current();
    state.put("consoleUserId", caller.map(value -> value.userId().toString()).orElse(null));
    String tenant;
    try {
      tenant = TenantContext.require().projectId().toString();
    } catch (RuntimeException absent) {
      tenant = null;
    }
    state.put("tenantProjectId", tenant);
    state.put("mdcUserId", MDC.get(LogContext.USER_ID));
    state.put("thread", Thread.currentThread().getName());
    return state;
  }

  @RestController
  static class VerifiedOnlyRoutes {

    @GetMapping("/v1/console/test/verified")
    @ConsolePermission(scope = Scope.AUTHENTICATED)
    Map<String, Object> verified() {
      return Map.of("userId", ConsoleContext.require().userId().toString());
    }

    @DeleteMapping("/v1/console/test/no-content")
    @ConsolePermission(scope = Scope.AUTHENTICATED)
    ResponseEntity<Void> noContent() {
      ConsoleContext.require();
      return ResponseEntity.noContent().build();
    }
  }

  @RestController
  static class MachineContextProbe {

    @GetMapping("/v1/test/context-probe")
    Map<String, Object> probe() {
      return state();
    }
  }
}
