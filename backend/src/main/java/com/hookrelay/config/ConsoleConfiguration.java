package com.hookrelay.config;

import com.hookrelay.auth.apikey.ApiKeyGenerator;
import com.hookrelay.auth.apikey.ApiKeyManagementService;
import com.hookrelay.auth.apikey.ApiKeyRepository;
import com.hookrelay.auth.console.ConsoleAccessDeniedHandler;
import com.hookrelay.auth.console.ConsoleActionLimiter;
import com.hookrelay.auth.console.ConsoleAuthenticationEntryPoint;
import com.hookrelay.auth.console.ConsoleJwtDecoderFactory;
import com.hookrelay.auth.console.ConsolePrincipalConverter;
import com.hookrelay.auth.console.ConsoleRateLimiter;
import com.hookrelay.auth.console.ConsoleRequestMetrics;
import com.hookrelay.auth.console.ConsoleUserInterceptor;
import com.hookrelay.auth.console.OidcUserInfoClaimsLookup;
import com.hookrelay.auth.keycloak.KeycloakAdminClaimsLookup;
import com.hookrelay.auth.keycloak.KeycloakAdminClient;
import com.hookrelay.auth.user.AuthoritativeUserClaimsLookup;
import com.hookrelay.auth.user.UserOffboardingJob;
import com.hookrelay.auth.user.UserOffboardingRepository;
import com.hookrelay.auth.user.UserOffboardingService;
import com.hookrelay.auth.user.UserProvisioningService;
import com.hookrelay.auth.user.UserRepository;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import com.hookrelay.notification.application.EmailComposer;
import com.hookrelay.notification.application.EmailNotificationService;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.template.DashboardLinks;
import com.hookrelay.organization.api.ConsolePermissionCoverageValidator;
import com.hookrelay.organization.api.ConsolePermissionInterceptor;
import com.hookrelay.organization.application.ConsoleAccessService;
import com.hookrelay.organization.application.ConsoleAuditLogAdapter;
import com.hookrelay.organization.application.ConsoleAuditMutationListeners;
import com.hookrelay.organization.application.ConsoleMembershipQueryAdapter;
import com.hookrelay.organization.application.InvitationMail;
import com.hookrelay.organization.application.InvitationService;
import com.hookrelay.organization.application.InvitationTokens;
import com.hookrelay.organization.application.MembershipService;
import com.hookrelay.organization.application.OrganizationAuditService;
import com.hookrelay.organization.application.OrganizationDeactivationService;
import com.hookrelay.organization.application.OrganizationMutationGuard;
import com.hookrelay.organization.application.OrganizationOffboardingAdapter;
import com.hookrelay.organization.application.OrganizationService;
import com.hookrelay.organization.application.SecurityMail;
import com.hookrelay.organization.repository.EmailRecipientRepository;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationAuditRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import com.hookrelay.outbox.OutboxProperties;
import com.hookrelay.project.application.ProjectService;
import com.hookrelay.project.repository.ProjectRepository;
import com.hookrelay.retention.RetentionProperties;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.annotation.Order;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AuthenticationEntryPointFailureHandler;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Every bean of the console API (step A.2 of {@code docs/AUTH_PLAN.md}, ADR-029), declared or
 * imported here and only when {@code hookrelay.console.enabled} is true. With the console disabled
 * none of them exists, so a machine key that reaches a {@code /v1/console} path through the
 * admission filter gets the ordinary 404 and no console handler can run with an API-key tenant.
 * Console controllers are found by component scanning and carry the same condition; steps A.3 to
 * A.8 add their beans to the import list. Step A.3 adds the organization, membership and audit
 * beans, the permission interceptor and {@link ConsolePermissionCoverageValidator}, which fails
 * start-up for a console handler without {@code @ConsolePermission} (default deny). Step A.4 adds
 * the invitation beans, step A.5 the project and API-key beans and the {@code ConsoleAuditLog}
 * adapter they write the audit log through. Step A.6 adds {@link ConsoleAuditMutationListeners},
 * the endpoint and delivery mutation listeners through which the existing endpoint, subscription
 * and replay services lock and audit a console mutation; while the console is disabled, {@link
 * MutationListenerDefaults} declares their no-op defaults instead. Step A.7 adds offboarding: the
 * Keycloak admin client, account deletion with its organization port and its scheduled retry loop
 * ({@link #userOffboardingJob}, the sixth scheduler loop), organization deactivation, and the
 * choice of the live claim lookup ({@link #authoritativeUserClaimsLookup}). Step A.8 adds the
 * console's request window ({@link ConsoleRateLimiter}, charged by {@link ConsoleUserInterceptor})
 * and the per-action quotas ({@link ConsoleActionLimiter}, charged by the limited operations).
 *
 * <p>{@code consoleSecurityFilterChain} (order 1) takes {@code /v1/console} and everything under it
 * (Spring Security's path-pattern matcher on the path within the application):
 *
 * <ul>
 *   <li>every request must carry a valid access token ({@code Authorization: Bearer}); the decoder
 *       and its checks are {@link ConsoleJwtDecoderFactory}'s, the principal {@link
 *       ConsolePrincipalConverter}'s, without authorities;
 *   <li>a missing, rejected or unusable token is the 401 of {@link
 *       ConsoleAuthenticationEntryPoint}; an unusable one (for example JWKS unreachable for an
 *       unknown key) is answered 401 as well, never 500, because the failure handler does not
 *       rethrow Spring Security's {@code AuthenticationServiceException};
 *   <li>stateless; CSRF protection is off because the chain accepts only the {@code Authorization}
 *       header and never a cookie, so there is no ambient credential to forge; request cache,
 *       anonymous user, form login, HTTP Basic and logout are off;
 *   <li>headers: Spring Security's cache-control writer and its {@code X-XSS-Protection: 0} are
 *       off, and every console response gets exactly {@code Cache-Control: no-store} (the writer
 *       never adds a header the application already set), leaving {@code X-Content-Type-Options:
 *       nosniff} and {@code X-Frame-Options: DENY} (and HSTS on secure requests only, which the
 *       internal hop is not).
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnBooleanProperty("hookrelay.console.enabled")
@Import({
  ConsoleWebConfiguration.class,
  ConsoleRequestMetrics.class,
  ConsoleJwtDecoderFactory.class,
  ConsoleAuthenticationEntryPoint.class,
  ConsoleAccessDeniedHandler.class,
  ConsoleRateLimiter.class,
  ConsoleActionLimiter.class,
  ConsoleUserInterceptor.class,
  UserRepository.class,
  UserProvisioningService.class,
  KeycloakAdminClient.class,
  UserOffboardingRepository.class,
  UserOffboardingService.class,
  OrganizationRepository.class,
  MembershipRepository.class,
  OrganizationAuditRepository.class,
  OrganizationAuditService.class,
  ConsoleAccessService.class,
  OrganizationMutationGuard.class,
  OrganizationService.class,
  MembershipService.class,
  InvitationRepository.class,
  EmailRecipientRepository.class,
  InvitationTokens.class,
  InvitationService.class,
  ConsoleMembershipQueryAdapter.class,
  ConsoleAuditLogAdapter.class,
  ConsoleAuditMutationListeners.class,
  ProjectRepository.class,
  ProjectService.class,
  ApiKeyRepository.class,
  ApiKeyGenerator.class,
  ApiKeyManagementService.class,
  OrganizationOffboardingAdapter.class,
  OrganizationDeactivationService.class,
  ConsolePermissionInterceptor.class,
  ConsolePermissionCoverageValidator.class
})
public class ConsoleConfiguration {

  /**
   * The live claim lookup of provisioning's equal-{@code iat} conflicts ({@code docs/AUTH_PLAN.md}
   * A.2 H.3): the Keycloak Admin REST API when {@code hookrelay.console.keycloak-admin} is
   * configured (step A.7), otherwise the OIDC {@code userinfo} endpoint with the request's token.
   */
  @Bean
  AuthoritativeUserClaimsLookup authoritativeUserClaimsLookup(
      ConsoleProperties properties, KeycloakAdminClient keycloak, ObjectMapper mapper) {
    if (properties.keycloakAdmin().configured()) {
      return new KeycloakAdminClaimsLookup(keycloak);
    }
    return new OidcUserInfoClaimsLookup(properties, mapper);
  }

  /**
   * The invitation's mails ({@code docs/EMAIL_PLAN.md} E3): links on the dashboard's origin only.
   */
  @Bean
  InvitationMail invitationMail(
      EmailNotificationService emails,
      EmailComposer composer,
      ConsoleProperties console,
      NotificationEmailProperties email,
      ObjectProvider<Clock> clock) {
    return new InvitationMail(
        emails,
        composer,
        new DashboardLinks(console.dashboardBaseUrl()),
        email,
        clock.getIfUnique(Clock::systemUTC));
  }

  /**
   * The security notifications ({@code docs/EMAIL_PLAN.md} E4): links on the dashboard's origin
   * only; every notification runs in a savepoint of its trigger's transaction.
   */
  @Bean
  SecurityMail securityMail(
      EmailNotificationService emails,
      EmailComposer composer,
      ConsoleProperties console,
      NotificationEmailProperties email,
      EmailRecipientRepository recipients,
      OrganizationRepository organizations,
      ProjectRepository projects,
      MembershipRepository memberships,
      PlatformTransactionManager transactionManager,
      ObjectProvider<Clock> clock) {
    return new SecurityMail(
        emails,
        composer,
        new DashboardLinks(console.dashboardBaseUrl()),
        email,
        recipients,
        organizations,
        projects,
        memberships,
        transactionManager,
        clock.getIfUnique(Clock::systemUTC));
  }

  /**
   * The retry loop of account deletions (step A.7, H.1 step 4). One scheduler thread per scheduled
   * loop: start-up fails when {@code spring.task.scheduling.pool.size} is below the loops this
   * instance runs, offboarding included ({@link SchedulerLoops}).
   */
  @Bean
  UserOffboardingJob userOffboardingJob(
      UserOffboardingRepository users,
      UserOffboardingService offboarding,
      MeterRegistry registry,
      TaskSchedulingProperties scheduling,
      OutboxProperties outbox,
      ObjectProvider<DeliveryDispatcherProperties> dispatcher,
      RetentionProperties retention,
      ObjectProvider<NotificationEmailProperties> email) {
    DeliveryDispatcherProperties dispatcherProperties = dispatcher.getIfAvailable();
    NotificationEmailProperties emailProperties = email.getIfAvailable();
    SchedulerLoops.require(
        scheduling.getPool().getSize(),
        retention.enabled(),
        outbox.enabled(),
        dispatcherProperties != null && dispatcherProperties.enabled(),
        true,
        emailProperties != null && emailProperties.enabled());
    return new UserOffboardingJob(users, offboarding, registry, Clock.systemUTC());
  }

  @Bean
  @Order(1)
  SecurityFilterChain consoleSecurityFilterChain(
      HttpSecurity http,
      ConsoleJwtDecoderFactory decoders,
      ConsoleAuthenticationEntryPoint entryPoint,
      ConsoleAccessDeniedHandler accessDeniedHandler)
      throws Exception {
    AuthenticationEntryPointFailureHandler failureHandler =
        new AuthenticationEntryPointFailureHandler(entryPoint);
    failureHandler.setRethrowAuthenticationServiceException(false);
    http.securityMatcher("/v1/console", "/v1/console/**")
        .authorizeHttpRequests(requests -> requests.anyRequest().authenticated())
        .oauth2ResourceServer(resourceServer ->
            resourceServer
                .jwt(jwt ->
                    jwt.decoder(decoders.create())
                        .jwtAuthenticationConverter(new ConsolePrincipalConverter()))
                .authenticationEntryPoint(entryPoint)
                .accessDeniedHandler(accessDeniedHandler)
                .withObjectPostProcessor(new FailureHandlerPostProcessor(failureHandler)))
        .sessionManagement(
            session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
        .csrf(AbstractHttpConfigurer::disable)
        .requestCache(AbstractHttpConfigurer::disable)
        .anonymous(AbstractHttpConfigurer::disable)
        .formLogin(AbstractHttpConfigurer::disable)
        .httpBasic(AbstractHttpConfigurer::disable)
        .logout(AbstractHttpConfigurer::disable)
        .headers(headers ->
            headers
                .cacheControl(HeadersConfigurer.CacheControlConfig::disable)
                .xssProtection(HeadersConfigurer.XXssConfig::disable)
                .addHeaderWriter(new StaticHeadersWriter("Cache-Control", "no-store")));
    return http.build();
  }

  /**
   * Gives the bearer-token filter a failure handler that answers an {@code
   * AuthenticationServiceException} (a token that could not be checked) with the entry point's 401
   * instead of rethrowing it as a 500. A named class, not a lambda, because Spring Security applies
   * an object post-processor by its generic type.
   */
  static final class FailureHandlerPostProcessor
      implements ObjectPostProcessor<BearerTokenAuthenticationFilter> {

    private final AuthenticationEntryPointFailureHandler failureHandler;

    FailureHandlerPostProcessor(AuthenticationEntryPointFailureHandler failureHandler) {
      this.failureHandler = failureHandler;
    }

    @Override
    public <O extends BearerTokenAuthenticationFilter> O postProcess(O filter) {
      filter.setAuthenticationFailureHandler(failureHandler);
      return filter;
    }
  }
}
