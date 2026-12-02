package com.hookrelay.config;

import com.hookrelay.auth.ApiKeyAuthenticationFilter;
import com.hookrelay.common.RequestBodySizeLimitFilter;
import com.hookrelay.common.RequestIdFilter;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Registers the application filters for every path (ADR-016, ADR-022). The request-id filter runs
 * first, so every answer of the admission filters carries {@code X-Request-Id} and every line they
 * log carries {@code requestId}; authentication runs before the body cap, so unauthenticated
 * requests are rejected before their bodies are buffered. All three filters are registered for
 * {@code REQUEST}, {@code ASYNC} and {@code ERROR} dispatches; as {@code OncePerRequestFilter}s
 * they filter {@code REQUEST} dispatches and pass {@code ASYNC} and {@code ERROR} dispatches
 * through unchanged.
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
