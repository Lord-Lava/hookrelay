package com.hookrelay.config;

import com.hookrelay.auth.ApiKeyAuthenticationFilter;
import com.hookrelay.auth.RequestContextCleanupFilter;
import com.hookrelay.common.RequestBodySizeLimitFilter;
import com.hookrelay.common.RequestIdFilter;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Registers the application filters for every path (ADR-016, ADR-022, ADR-029). The order is
 * request id ({@code HIGHEST_PRECEDENCE + 5}), request-context cleanup ({@code + 6}), API-key
 * admission ({@code + 10}), body cap ({@code + 20}), then Spring Security's {@code
 * springSecurityFilterChain} (order {@code -100}, Boot's {@code spring.security.filter.order}
 * default) and the dispatcher servlet.
 *
 * <ul>
 *   <li>The request-id filter runs first, so every answer of the filters after it carries {@code
 *       X-Request-Id} and every line they log carries {@code requestId}.
 *   <li>The cleanup filter wraps everything after it and clears the console caller, the tenant
 *       context and MDC {@code userId} in a {@code finally} (decision D-A17).
 *   <li>Authentication runs before the body cap, so unauthenticated machine requests are rejected
 *       before their bodies are buffered. Console requests pass the admission filter and are
 *       buffered up to the cap before the console chain checks their token; accepted because only
 *       the dashboard's backend-for-frontend on the internal network reaches them (ADR-029).
 * </ul>
 *
 * <p>All four filters are registered for {@code REQUEST}, {@code ASYNC} and {@code ERROR}
 * dispatches; as {@code OncePerRequestFilter}s they filter {@code REQUEST} dispatches and pass
 * {@code ASYNC} and {@code ERROR} dispatches through unchanged.
 */
@Configuration(proxyBeanMethods = false)
public class FilterConfiguration {

  @Bean
  FilterRegistrationBean<RequestIdFilter> requestIdFilterRegistration(RequestIdFilter filter) {
    FilterRegistrationBean<RequestIdFilter> registration = new FilterRegistrationBean<>(filter);
    registration.addUrlPatterns("/*");
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
    registration.setDispatcherTypes(
        DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
    return registration;
  }

  @Bean
  FilterRegistrationBean<RequestContextCleanupFilter> requestContextCleanupFilterRegistration(
      RequestContextCleanupFilter filter) {
    FilterRegistrationBean<RequestContextCleanupFilter> registration =
        new FilterRegistrationBean<>(filter);
    registration.addUrlPatterns("/*");
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 6);
    registration.setDispatcherTypes(
        DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
    return registration;
  }

  @Bean
  FilterRegistrationBean<ApiKeyAuthenticationFilter> apiKeyAuthFilterRegistration(
      ApiKeyAuthenticationFilter filter) {
    FilterRegistrationBean<ApiKeyAuthenticationFilter> registration =
        new FilterRegistrationBean<>(filter);
    registration.addUrlPatterns("/*");
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
    registration.setDispatcherTypes(
        DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
    return registration;
  }

  @Bean
  FilterRegistrationBean<RequestBodySizeLimitFilter> requestBodySizeLimitFilterRegistration(
      RequestBodySizeLimitFilter filter) {
    FilterRegistrationBean<RequestBodySizeLimitFilter> registration =
        new FilterRegistrationBean<>(filter);
    registration.addUrlPatterns("/*");
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
    registration.setDispatcherTypes(
        DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
    return registration;
  }
}
