package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.RequestContextCleanupFilter;
import com.hookrelay.auth.apikey.ApiKeyGenerator;
import com.hookrelay.auth.apikey.ApiKeyManagementService;
import com.hookrelay.auth.keycloak.KeycloakAdminClient;
import com.hookrelay.auth.user.AuthoritativeUserClaimsLookup;
import com.hookrelay.auth.user.UserOffboardingJob;
import com.hookrelay.auth.user.UserOffboardingService;
import com.hookrelay.auth.user.UserProvisioningService;
import com.hookrelay.auth.user.UserRepository;
import com.hookrelay.config.PathRejectedRequestHandler;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.organization.api.ConsolePermissionInterceptor;
import com.hookrelay.organization.application.MembershipService;
import com.hookrelay.organization.application.OrganizationService;
import com.hookrelay.project.application.ProjectService;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.firewall.RequestRejectedHandler;

/**
 * With {@code hookrelay.console.enabled=false} no console bean exists (step A.2 of {@code
 * docs/AUTH_PLAN.md}, D): no bean whose class name starts with {@code Console} or that lives in a
 * {@code console} package or, since step A.3, in {@code com.hookrelay.organization} and, since step
 * A.5, in {@code com.hookrelay.project} or {@code com.hookrelay.auth.apikey} and, since step A.7,
 * in {@code com.hookrelay.auth.keycloak} (and the offboarding loop, so a disabled console runs one
 * scheduler loop less), apart from the {@link ConsoleProperties} binding the admission filter
 * reads. The two beans that exist whatever the setting, {@link RequestContextCleanupFilter} and the
 * firewall's {@link PathRejectedRequestHandler}, are named so that the pattern does not match them.
 * The context is the full servlet application (random port), as in production.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleBeansConditionalTest extends AbstractHookRelayIntegrationTest {

  private static final Set<Class<?>> ALLOWED = Set.of(ConsoleProperties.class);

  @Autowired private ConfigurableApplicationContext context;

  @Test
  void givenConsoleDisabled_whenContextStarted_thenNoConsoleBeanExists() {
    // Given: the default configuration (console disabled)
    assertThat(context.getBean(ConsoleProperties.class).enabled()).isFalse();

    // When: every bean of the context is inspected
    List<String> consoleBeans = new ArrayList<>();
    for (String name : context.getBeanDefinitionNames()) {
      Class<?> type = context.getType(name);
      if (type == null || ALLOWED.contains(type)) {
        continue;
      }
      String packageName = type.getPackageName();
      if (type.getSimpleName().startsWith("Console")
          || packageName.endsWith(".console")
          || packageName.contains(".console.")
          || packageName.startsWith("com.hookrelay.organization")
          || packageName.startsWith("com.hookrelay.project")
          || packageName.startsWith("com.hookrelay.auth.apikey")
          || packageName.startsWith("com.hookrelay.auth.keycloak")) {
        consoleBeans.add(name + " (" + type.getName() + ")");
      }
    }

    // Then: none, and none of the console's other beans; the always-present ones exist
    assertThat(consoleBeans).isEmpty();
    assertThat(context.getBeanNamesForType(UserRepository.class)).isEmpty();
    assertThat(context.getBeanNamesForType(UserProvisioningService.class)).isEmpty();
    assertThat(context.getBeanNamesForType(JwtDecoder.class)).isEmpty();
    assertThat(context.getBeanNamesForType(OrganizationService.class)).isEmpty();
    assertThat(context.getBeanNamesForType(MembershipService.class)).isEmpty();
    assertThat(context.getBeanNamesForType(ConsolePermissionInterceptor.class)).isEmpty();
    assertThat(context.getBeanNamesForType(ProjectService.class)).isEmpty();
    assertThat(context.getBeanNamesForType(ApiKeyManagementService.class)).isEmpty();
    assertThat(context.getBeanNamesForType(ApiKeyGenerator.class)).isEmpty();
    assertThat(context.getBeanNamesForType(KeycloakAdminClient.class)).isEmpty();
    assertThat(context.getBeanNamesForType(AuthoritativeUserClaimsLookup.class)).isEmpty();
    assertThat(context.getBeanNamesForType(UserOffboardingService.class)).isEmpty();
    assertThat(context.getBeanNamesForType(UserOffboardingJob.class)).isEmpty();
    assertThat(context.getBeanNamesForType(ConsoleRateLimiter.class)).isEmpty();
    assertThat(context.getBeanNamesForType(ConsoleActionLimiter.class)).isEmpty();
    assertThat(context.getBeansOfType(SecurityFilterChain.class)).hasSize(1);
    assertThat(context.getBean(RequestRejectedHandler.class))
        .isInstanceOf(PathRejectedRequestHandler.class);
    assertThat(context.getBeanNamesForType(RequestContextCleanupFilter.class)).hasSize(1);
    assertThat(context.getBeanNamesForType(ConsoleProperties.class)).hasSize(1);
  }
}
