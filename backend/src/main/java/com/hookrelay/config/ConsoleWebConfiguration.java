package com.hookrelay.config;

import com.hookrelay.auth.console.ConsoleUserInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Registers the console's handler interceptors for {@code /v1/console} and everything under it
 * (step A.2 of {@code docs/AUTH_PLAN.md}): {@link ConsoleUserInterceptor} first; step A.3 adds the
 * permission interceptor after it. Imported by {@link ConsoleConfiguration} only, so it exists only
 * with {@code hookrelay.console.enabled}.
 */
public class ConsoleWebConfiguration implements WebMvcConfigurer {

  private final ConsoleUserInterceptor consoleUserInterceptor;

  public ConsoleWebConfiguration(ConsoleUserInterceptor consoleUserInterceptor) {
    this.consoleUserInterceptor = consoleUserInterceptor;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry
        .addInterceptor(consoleUserInterceptor)
        .addPathPatterns("/v1/console", "/v1/console/**");
  }
}
