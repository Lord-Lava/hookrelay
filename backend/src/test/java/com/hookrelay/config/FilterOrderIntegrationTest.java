package com.hookrelay.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import jakarta.servlet.Filter;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.AbstractFilterRegistrationBean;
import org.springframework.boot.web.servlet.DelegatingFilterProxyRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.ServletContextInitializerBeans;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The servlet filter order and the two security filter chains of step A.2 ({@code
 * docs/AUTH_PLAN.md}, H.1; ADR-029), with the console enabled: request id, request-context cleanup,
 * API-key admission and the body cap run before {@code springSecurityFilterChain}; the console
 * chain (first) validates bearer tokens, and the default chain (every other request) holds no
 * filter at all, so it cannot change a machine response. The order and the chains are logged as the
 * step's filter-order evidence.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class FilterOrderIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final Logger LOG = LoggerFactory.getLogger(FilterOrderIntegrationTest.class);
  private static final TestOidcProvider OIDC = TestOidcProvider.start();

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @Autowired private ConfigurableApplicationContext context;
  @Autowired private FilterChainProxy springSecurityFilterChain;

  @Test
  void
      givenConsoleEnabled_whenServletFiltersRegistered_thenAdmissionFiltersRunBeforeSpringSecurity() {
    // Given: every filter registration of the application context, in registration order
    List<String> order = new ArrayList<>();
    for (ServletContextInitializer initializer :
        new ServletContextInitializerBeans(context.getBeanFactory())) {
      if (initializer instanceof AbstractFilterRegistrationBean<?> registration) {
        order.add(name(registration) + "@" + registration.getOrder());
      }
    }

    // When
    LOG.info("A.2 servlet filter order: {}", order);
    List<String> names =
        order.stream().map(entry -> entry.substring(0, entry.indexOf('@'))).toList();

    // Then
    assertThat(names)
        .containsSubsequence(
            "RequestIdFilter",
            "RequestContextCleanupFilter",
            "ApiKeyAuthenticationFilter",
            "RequestBodySizeLimitFilter",
            "springSecurityFilterChain");
  }

  @Test
  void givenConsoleEnabled_whenSecurityChainsInspected_thenConsoleChainFirstAndDefaultChainEmpty() {
    // Given
    List<SecurityFilterChain> chains = springSecurityFilterChain.getFilterChains();

    // When
    for (SecurityFilterChain chain : chains) {
      LOG.info(
          "A.2 security filter chain: {}",
          chain.getFilters().stream().map(filter -> filter.getClass().getSimpleName()).toList());
    }

    // Then
    assertThat(chains).hasSize(2);
    assertThat(chains.getFirst().getFilters())
        .anySatisfy(
            filter -> assertThat(filter).isInstanceOf(BearerTokenAuthenticationFilter.class));
    assertThat(chains.getLast().getFilters()).isEmpty();
  }

  private static String name(AbstractFilterRegistrationBean<?> registration) {
    if (registration instanceof DelegatingFilterProxyRegistrationBean) {
      return registration.getFilterName();
    }
    Filter filter = registration.getFilter();
    return filter == null ? registration.getFilterName() : filter.getClass().getSimpleName();
  }
}
