package com.hookrelay.config;

import com.hookrelay.auth.ApiKeyAuthenticationFilter;
import com.hookrelay.common.RequestBodySizeLimitFilter;
import jakarta.servlet.DispatcherType;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Registers the admission filters for every path (ADR-016). Authentication runs before the body
 * cap, so unauthenticated requests are rejected before their bodies are buffered. Both filters are
 * registered for {@code REQUEST}, {@code ASYNC} and {@code ERROR} dispatches; as {@code
 * OncePerRequestFilter}s they filter {@code REQUEST} dispatches and pass {@code ASYNC} and {@code
 * ERROR} dispatches through unchanged.
 */
@Configuration(proxyBeanMethods = false)
public class FilterConfiguration {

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
