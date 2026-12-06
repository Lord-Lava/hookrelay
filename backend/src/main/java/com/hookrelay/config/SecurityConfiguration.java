package com.hookrelay.config;

import com.hookrelay.common.ProblemResponseWriter;
import com.hookrelay.console.ConsoleProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.security.web.DefaultSecurityFilterChain;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.util.matcher.AnyRequestMatcher;

/**
 * Spring Security beside the default-deny API-key admission of ADR-016 (step A.2 of {@code
 * docs/AUTH_PLAN.md}, ADR-029). Present whether or not the console is enabled.
 *
 * <ul>
 *   <li>{@code defaultSecurityFilterChain} matches every request that the console chain ({@code
 *       ConsoleConfiguration}, order 1, only with {@code hookrelay.console.enabled}) does not, and
 *       every request when the console is disabled. It holds no filter at all: no header writer, no
 *       session, CSRF, request cache, security context, anonymous user, login or logout, so Spring
 *       Security adds nothing to these requests and their responses, and admission remains the
 *       servlet filters' ({@code ApiKeyAuthenticationFilter} runs before Spring Security's {@code
 *       FilterChainProxy}, see {@code FilterConfiguration}). The same holds on the management port,
 *       where Boot registers the proxy as well.
 *   <li>The proxy's {@code StrictHttpFirewall} still applies to every request, at its defaults;
 *       {@link PathRejectedRequestHandler} answers its rejections with the existing 400 path
 *       problem (decision D-A16). WebSecurity picks the single {@link RequestRejectedHandler} bean
 *       up (Spring Security 7.1.2 {@code WebSecurity.setApplicationContext}).
 *   <li>{@link ConsoleProperties} is bound here, so the admission filter can read whether the
 *       console is enabled; it is the only console-related bean of a context without the console.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ConsoleProperties.class)
public class SecurityConfiguration {

  /** Every request the console chain does not take; no filter, see the class description. */
  @Bean
  @Order(2)
  SecurityFilterChain defaultSecurityFilterChain() {
    return new DefaultSecurityFilterChain(AnyRequestMatcher.INSTANCE);
  }

  @Bean
  RequestRejectedHandler pathRejectedRequestHandler(ProblemResponseWriter problemWriter) {
    return new PathRejectedRequestHandler(problemWriter);
  }
}
