package com.hookrelay.config;

import com.hookrelay.auth.apikey.ApiKeyGenerator;
import com.hookrelay.auth.apikey.ApiKeyManagementService;
import com.hookrelay.auth.apikey.ApiKeyRepository;
import com.hookrelay.auth.console.ConsoleAccessDeniedHandler;
import com.hookrelay.auth.console.ConsoleAuthenticationEntryPoint;
import com.hookrelay.auth.console.ConsoleJwtDecoderFactory;
import com.hookrelay.auth.console.ConsolePrincipalConverter;
import com.hookrelay.auth.console.ConsoleRequestMetrics;
import com.hookrelay.auth.console.ConsoleUserInterceptor;
import com.hookrelay.auth.console.OidcUserInfoClaimsLookup;
import com.hookrelay.auth.user.UserProvisioningService;
import com.hookrelay.auth.user.UserRepository;
import com.hookrelay.organization.api.ConsolePermissionCoverageValidator;
import com.hookrelay.organization.api.ConsolePermissionInterceptor;
import com.hookrelay.organization.application.ConsoleAccessService;
import com.hookrelay.organization.application.ConsoleAuditLogAdapter;
import com.hookrelay.organization.application.ConsoleAuditMutationListeners;
import com.hookrelay.organization.application.ConsoleMembershipQueryAdapter;
import com.hookrelay.organization.application.InvitationService;
import com.hookrelay.organization.application.InvitationTokens;
import com.hookrelay.organization.application.MembershipService;
import com.hookrelay.organization.application.OrganizationAuditService;
import com.hookrelay.organization.application.OrganizationMutationGuard;
import com.hookrelay.organization.application.OrganizationService;
import com.hookrelay.organization.repository.InvitationRepository;
import com.hookrelay.organization.repository.MembershipRepository;
import com.hookrelay.organization.repository.OrganizationAuditRepository;
import com.hookrelay.organization.repository.OrganizationRepository;
import com.hookrelay.project.application.ProjectService;
import com.hookrelay.project.repository.ProjectRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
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
 * MutationListenerDefaults} declares their no-op defaults instead.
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
  ConsoleUserInterceptor.class,
  OidcUserInfoClaimsLookup.class,
  UserRepository.class,
  UserProvisioningService.class,
  OrganizationRepository.class,
  MembershipRepository.class,
  OrganizationAuditRepository.class,
  OrganizationAuditService.class,
  ConsoleAccessService.class,
  OrganizationMutationGuard.class,
  OrganizationService.class,
  MembershipService.class,
  InvitationRepository.class,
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
  ConsolePermissionInterceptor.class,
  ConsolePermissionCoverageValidator.class
})
public class ConsoleConfiguration {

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
