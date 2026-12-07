package com.hookrelay.config;

import com.hookrelay.auth.console.ConsoleUserInterceptor;
import com.hookrelay.organization.api.ConsolePermissionInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Registers the console's handler interceptors for {@code /v1/console} and everything under it
 * (step A.2 of {@code docs/AUTH_PLAN.md}): {@link ConsoleUserInterceptor} first, then {@link
 * ConsolePermissionInterceptor} (step A.3), both at the default order, so they run in registration
 * order and the permission check always sees a resolved, active user. Imported by {@link
 * ConsoleConfiguration} only, so it exists only with {@code hookrelay.console.enabled}.
 */
public class ConsoleWebConfiguration implements WebMvcConfigurer {

  private final ConsoleUserInterceptor consoleUserInterceptor;
  private final ConsolePermissionInterceptor consolePermissionInterceptor;

  public ConsoleWebConfiguration(
      ConsoleUserInterceptor consoleUserInterceptor,
      ConsolePermissionInterceptor consolePermissionInterceptor) {
    this.consoleUserInterceptor = consoleUserInterceptor;
    this.consolePermissionInterceptor = consolePermissionInterceptor;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry
        .addInterceptor(consoleUserInterceptor)
        .addPathPatterns("/v1/console", "/v1/console/**");
    registry
        .addInterceptor(consolePermissionInterceptor)
        .addPathPatterns("/v1/console", "/v1/console/**");
  }
}
