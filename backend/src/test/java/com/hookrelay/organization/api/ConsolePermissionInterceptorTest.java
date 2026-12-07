package com.hookrelay.organization.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.ProjectIdentity;
import com.hookrelay.auth.TenantContext;
import com.hookrelay.auth.UserActor;
import com.hookrelay.auth.console.ConsoleRequestMetrics;
import com.hookrelay.common.InvalidRequestException;
import com.hookrelay.console.ConsoleCaller;
import com.hookrelay.console.ConsoleContext;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.ConsolePermission.Scope;
import com.hookrelay.console.Permission;
import com.hookrelay.console.Role;
import com.hookrelay.organization.application.ConsoleAccessService;
import com.hookrelay.organization.application.InsufficientRoleException;
import com.hookrelay.organization.application.OrganizationAccess;
import com.hookrelay.organization.application.OrganizationNotFoundException;
import com.hookrelay.organization.application.ProjectAccess;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

/**
 * Pure unit tests for {@link ConsolePermissionInterceptor} ({@code docs/AUTH_PLAN.md} step A.3,
 * H.4): the selector is resolved only through {@link ConsoleAccessService}, a malformed selector is
 * a 400 before any lookup, a denial leaves every context untouched, and only after both checks pass
 * are {@link ConsoleContext} (and, for a project route, {@link TenantContext}) set. Tests follow
 * BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ConsolePermissionInterceptorTest {

  private static final UUID USER = UUID.fromString("1c2d3e4f-5a6b-4c7d-8e9f-0a1b2c3d4e5f");
  private static final UUID ORGANIZATION = UUID.fromString("2d3e4f5a-6b7c-4d8e-9f0a-1b2c3d4e5f60");
  private static final UUID PROJECT = UUID.fromString("3e4f5a6b-7c8d-4e9f-8a1b-2c3d4e5f6071");
  private static final ConsoleCaller CALLER = new ConsoleCaller(USER, "subject", true);

  @Mock private ConsoleAccessService access;
  @Mock private ConsoleRequestMetrics metrics;

  private ConsolePermissionInterceptor interceptor;
  private final MockHttpServletResponse response = new MockHttpServletResponse();

  /** Handler methods of each scope. */
  static class Handlers {

    @ConsolePermission(value = Permission.ORG_UPDATE, scope = Scope.ORGANIZATION)
    public void organization() {}

    @ConsolePermission(value = Permission.ENDPOINT_WRITE, scope = Scope.PROJECT)
    public void project() {}

    @ConsolePermission(scope = Scope.AUTHENTICATED)
    public void authenticated() {}

    public void unannotated() {}
  }

  @BeforeEach
  void setUp() {
    interceptor = new ConsolePermissionInterceptor(access, metrics);
    ConsoleContext.set(CALLER);
  }

  @AfterEach
  void clearContexts() {
    ConsoleContext.clear();
    TenantContext.clear();
  }

  // ==================== ORGANIZATION SCOPE ====================

  @Test
  void givenMemberWithPermission_whenOrganizationRoute_thenAccessStoredInConsoleContext() {
    // Given
    when(access.authorizeOrganization(USER, ORGANIZATION, Permission.ORG_UPDATE))
        .thenReturn(new OrganizationAccess(ORGANIZATION, Role.ADMIN));

    // When
    boolean proceed =
        interceptor.preHandle(
            request(Map.of("organizationId", ORGANIZATION.toString())),
            response,
            handler("organization"));

    // Then: the IDs and role the lookup returned, and the route's permission; no tenant context
    assertThat(proceed).isTrue();
    ConsoleCaller caller = ConsoleContext.require();
    assertThat(caller.organizationId()).isEqualTo(ORGANIZATION);
    assertThat(caller.projectId()).isNull();
    assertThat(caller.role()).isEqualTo(Role.ADMIN);
    assertThat(caller.permission()).isEqualTo(Permission.ORG_UPDATE);
    assertThatThrownBy(TenantContext::require).isInstanceOf(RuntimeException.class);
  }

  @Test
  void givenNoMembership_whenOrganizationRoute_thenNotFoundCountedAndContextUntouched() {
    // Given
    when(access.authorizeOrganization(USER, ORGANIZATION, Permission.ORG_UPDATE))
        .thenThrow(new OrganizationNotFoundException());

    // When / Then
    assertThatThrownBy(() ->
            interceptor.preHandle(
                request(Map.of("organizationId", ORGANIZATION.toString())),
                response,
                handler("organization")))
        .isInstanceOf(OrganizationNotFoundException.class);
    verify(metrics).notFound();
    assertThat(ConsoleContext.require()).isEqualTo(CALLER);
  }

  @Test
  void givenRoleWithoutPermission_whenOrganizationRoute_thenForbiddenCountedAndContextUntouched() {
    // Given
    when(access.authorizeOrganization(USER, ORGANIZATION, Permission.ORG_UPDATE))
        .thenThrow(new InsufficientRoleException());

    // When / Then
    assertThatThrownBy(() ->
            interceptor.preHandle(
                request(Map.of("organizationId", ORGANIZATION.toString())),
                response,
                handler("organization")))
        .isInstanceOf(InsufficientRoleException.class);
    verify(metrics).forbidden();
    assertThat(ConsoleContext.require()).isEqualTo(CALLER);
  }

  @ParameterizedTest
  @ValueSource(strings = {"not-a-uuid", "1-1-1-1-1", "2d3e4f5a6b7c4d8e9f0a1b2c3d4e5f60", " "})
  void givenMalformedSelector_whenOrganizationRoute_then400BeforeAnyLookup(String value) {
    // When / Then
    assertThatThrownBy(() ->
            interceptor.preHandle(
                request(Map.of("organizationId", value)), response, handler("organization")))
        .isInstanceOf(InvalidRequestException.class)
        .hasMessage("Request parameter 'organizationId' has an invalid value");
    verifyNoInteractions(access);
    assertThat(ConsoleContext.require()).isEqualTo(CALLER);
  }

  @Test
  void givenUpperCaseSelector_whenOrganizationRoute_thenAcceptedAsTheSameId() {
    // Given
    when(access.authorizeOrganization(USER, ORGANIZATION, Permission.ORG_UPDATE))
        .thenReturn(new OrganizationAccess(ORGANIZATION, Role.OWNER));

    // When
    boolean proceed =
        interceptor.preHandle(
            request(Map.of("organizationId", ORGANIZATION.toString().toUpperCase())),
            response,
            handler("organization"));

    // Then
    assertThat(proceed).isTrue();
    assertThat(ConsoleContext.require().organizationId()).isEqualTo(ORGANIZATION);
  }

  // ==================== PROJECT SCOPE ====================

  @Test
  void givenMemberWithPermission_whenProjectRoute_thenConsoleAndTenantContextsSet() {
    // Given
    when(access.authorizeProject(USER, PROJECT, Permission.ENDPOINT_WRITE))
        .thenReturn(new ProjectAccess(ORGANIZATION, PROJECT, Role.DEVELOPER));

    // When
    boolean proceed =
        interceptor.preHandle(
            request(Map.of("projectId", PROJECT.toString())), response, handler("project"));

    // Then: the existing services read the project through TenantContext, with the caller as
    // the actor instead of an API key (step A.5)
    assertThat(proceed).isTrue();
    assertThat(TenantContext.require())
        .isEqualTo(new ProjectIdentity(ORGANIZATION, PROJECT, new UserActor(USER)));
    assertThat(ConsoleContext.require().projectId()).isEqualTo(PROJECT);
    assertThat(ConsoleContext.require().role()).isEqualTo(Role.DEVELOPER);
  }

  @Test
  void givenMappingWithoutProjectIdVariable_whenProjectRoute_thenIllegalState() {
    // When / Then: a wiring fault the start-up check rules out
    assertThatThrownBy(() ->
            interceptor.preHandle(
                request(Map.of("organizationId", ORGANIZATION.toString())),
                response,
                handler("project")))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(access);
  }

  // ==================== OTHER HANDLERS ====================

  @Test
  void givenAuthenticatedRoute_whenPreHandle_thenNoLookup() {
    // When
    boolean proceed = interceptor.preHandle(request(Map.of()), response, handler("authenticated"));

    // Then
    assertThat(proceed).isTrue();
    verifyNoInteractions(access);
    assertThat(ConsoleContext.require()).isEqualTo(CALLER);
  }

  @Test
  void givenResourceHandler_whenPreHandle_thenPassesToItsNotFound() {
    // When / Then: an unknown console path reaches the resource handler, which answers 404
    assertThat(interceptor.preHandle(request(Map.of()), response, new ResourceHttpRequestHandler()))
        .isTrue();
    verifyNoInteractions(access);
  }

  @Test
  void givenControllerMethodWithoutAnnotation_whenPreHandle_thenRefused() {
    // When / Then: fail closed (start-up already refuses such a handler)
    assertThatThrownBy(
            () -> interceptor.preHandle(request(Map.of()), response, handler("unannotated")))
        .isInstanceOf(IllegalStateException.class);
    verify(access, never()).authorizeOrganization(any(), any(), any());
  }

  // ==================== OPTIONS ====================

  @Test
  void givenOptionsAnsweredBySpringMvc_whenPreHandle_thenPassesWithoutLookup() {
    // Given: Spring MVC's built-in OPTIONS answer is a handler method without the annotation
    MockHttpServletRequest options = request(Map.of());
    options.setMethod("OPTIONS");

    // When
    boolean proceed = interceptor.preHandle(options, response, handler("unannotated"));

    // Then: no 500, no lookup, no context change
    assertThat(proceed).isTrue();
    verifyNoInteractions(access, metrics);
    assertThat(ConsoleContext.require()).isEqualTo(CALLER);
  }

  @Test
  void givenOptionsMatchingAConsoleHandler_whenPreHandle_thenItsPermissionStillChecked() {
    // Given: a console handler that would serve OPTIONS keeps its checks
    MockHttpServletRequest options = request(Map.of("organizationId", ORGANIZATION.toString()));
    options.setMethod("OPTIONS");
    when(access.authorizeOrganization(USER, ORGANIZATION, Permission.ORG_UPDATE))
        .thenThrow(new OrganizationNotFoundException());

    // When / Then
    assertThatThrownBy(() -> interceptor.preHandle(options, response, handler("organization")))
        .isInstanceOf(OrganizationNotFoundException.class);
    verify(metrics).notFound();
  }

  // ==================== HELPERS ====================

  private static MockHttpServletRequest request(Map<String, String> variables) {
    MockHttpServletRequest request = new MockHttpServletRequest();
    request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, variables);
    return request;
  }

  private static HandlerMethod handler(String name) {
    try {
      return new HandlerMethod(new Handlers(), Handlers.class.getMethod(name));
    } catch (NoSuchMethodException missing) {
      throw new IllegalStateException(missing);
    }
  }
}
