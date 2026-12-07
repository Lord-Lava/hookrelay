package com.hookrelay.organization.api;

import static com.hookrelay.console.ConsolePermission.Scope.AUTHENTICATED;
import static com.hookrelay.console.ConsolePermission.Scope.ORGANIZATION;
import static com.hookrelay.console.ConsolePermission.Scope.PROJECT;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.hookrelay.auth.console.AllowUnverifiedEmail;
import com.hookrelay.console.ConsolePermission;
import com.hookrelay.console.Permission;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Pure unit tests for {@link ConsolePermissionCoverageValidator}, the default deny of console
 * routes ({@code docs/AUTH_PLAN.md} step A.3): start-up fails, naming the method, for a console
 * handler without {@link ConsolePermission}, for a scope whose selector variable is missing, for a
 * selector on an {@code AUTHENTICATED} route and for {@link AllowUnverifiedEmail} outside {@code
 * /v1/console/me}. The handler mapping is a Mockito mock holding real mapping infos and handler
 * methods. Tests follow BDD naming convention: givenX_whenY_thenZ.
 */
@ExtendWith(MockitoExtension.class)
class ConsolePermissionCoverageValidatorTest {

  @Mock private ListableBeanFactory beans;
  @Mock private RequestMappingHandlerMapping mapping;

  /** Handler methods of every shape the validator judges. */
  static class Handlers {

    @ConsolePermission(value = Permission.ORG_READ, scope = ORGANIZATION)
    public void organizationRoute() {}

    @ConsolePermission(value = Permission.PROJECT_READ, scope = PROJECT)
    public void projectRoute() {}

    @ConsolePermission(scope = AUTHENTICATED)
    public void authenticatedRoute() {}

    @AllowUnverifiedEmail
    @ConsolePermission(scope = AUTHENTICATED)
    public void me() {}

    public void unannotatedRoute() {}
  }

  // ==================== DEFAULT DENY TESTS ====================

  @Test
  void givenConsoleHandlerWithoutAnnotation_whenValidated_thenStartupFailsNamingMethod() {
    // Given
    Map<RequestMappingInfo, HandlerMethod> handlers = validHandlers();
    handlers.put(
        info("/v1/console/organizations/{organizationId}/secret", RequestMethod.GET),
        handler("unannotatedRoute"));
    ConsolePermissionCoverageValidator validator = validatorFor(handlers);

    // When / Then
    assertThatThrownBy(validator::afterSingletonsInstantiated)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            Handlers.class.getName() + "#unannotatedRoute has no @ConsolePermission")
        .hasMessageNotContaining("#organizationRoute");
  }

  @Test
  void givenProjectScopedHandlerWithoutProjectIdVariable_whenValidated_thenStartupFails() {
    // Given: a project route whose path names an organization instead
    Map<RequestMappingInfo, HandlerMethod> handlers = validHandlers();
    handlers.put(
        info("/v1/console/organizations/{organizationId}/things", RequestMethod.GET),
        handler("projectRoute"));
    ConsolePermissionCoverageValidator validator = validatorFor(handlers);

    // When / Then
    assertThatThrownBy(validator::afterSingletonsInstantiated)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("#projectRoute needs the path variable {projectId} for its scope");
  }

  @Test
  void
      givenOrganizationScopedHandlerWithoutOrganizationIdVariable_whenValidated_thenStartupFails() {
    // Given
    Map<RequestMappingInfo, HandlerMethod> handlers = validHandlers();
    handlers.put(
        info("/v1/console/organizations/{id}", RequestMethod.PATCH), handler("organizationRoute"));
    ConsolePermissionCoverageValidator validator = validatorFor(handlers);

    // When / Then
    assertThatThrownBy(validator::afterSingletonsInstantiated)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "#organizationRoute needs the path variable {organizationId} for its scope");
  }

  @ParameterizedTest(name = "{1} at {0}")
  @CsvSource({
    "/v1/console/organizations/{organizationId}/projects/{projectId}, organizationRoute, projectId",
    "/v1/console/projects/{projectId}/organizations/{organizationId}, projectRoute, organizationId"
  })
  void givenScopedHandlerWithTheOtherScopesSelector_whenValidated_thenStartupFails(
      String path, String handlerName, String variable) {
    // Given: a scoped route that also binds the selector the interceptor does not authorize for
    // its scope (PR #48 review, comment 22)
    Map<RequestMappingInfo, HandlerMethod> handlers = validHandlers();
    handlers.put(info(path, RequestMethod.GET), handler(handlerName));
    ConsolePermissionCoverageValidator validator = validatorFor(handlers);

    // When / Then
    assertThatThrownBy(validator::afterSingletonsInstantiated)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "#" + handlerName + " must not have the path variable {" + variable + "}");
  }

  @Test
  void givenAuthenticatedHandlerWithSelectorVariable_whenValidated_thenStartupFails() {
    // Given: a selector that would never pass the membership lookup
    Map<RequestMappingInfo, HandlerMethod> handlers = validHandlers();
    handlers.put(
        info("/v1/console/projects/{projectId}/raw", RequestMethod.GET),
        handler("authenticatedRoute"));
    ConsolePermissionCoverageValidator validator = validatorFor(handlers);

    // When / Then
    assertThatThrownBy(validator::afterSingletonsInstantiated)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "#authenticatedRoute is AUTHENTICATED but its path has an organization or project"
                + " selector");
  }

  @Test
  void givenAllowUnverifiedEmailOutsideMe_whenValidated_thenStartupFails() {
    // Given
    Map<RequestMappingInfo, HandlerMethod> handlers = validHandlers();
    handlers.put(info("/v1/console/organizations", RequestMethod.POST), handler("me"));
    ConsolePermissionCoverageValidator validator = validatorFor(handlers);

    // When / Then
    assertThatThrownBy(validator::afterSingletonsInstantiated)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(
            "#me allows an unverified email outside GET and DELETE /v1/console/me");
  }

  @Test
  void
      givenAnnotatedConsoleHandlersAndUnannotatedMachineHandler_whenValidated_thenStartupContinues() {
    // Given: every console handler annotated correctly; a machine route needs no annotation
    Map<RequestMappingInfo, HandlerMethod> handlers = validHandlers();
    handlers.put(info("/v1/endpoints", RequestMethod.GET), handler("unannotatedRoute"));
    handlers.put(info("/v1/consoles", RequestMethod.GET), handler("unannotatedRoute"));
    ConsolePermissionCoverageValidator validator = validatorFor(handlers);

    // When / Then
    assertThatCode(validator::afterSingletonsInstantiated).doesNotThrowAnyException();
  }

  // ==================== HELPERS ====================

  /** A mapping set that passes: one handler of each scope and GET /v1/console/me. */
  private static Map<RequestMappingInfo, HandlerMethod> validHandlers() {
    Map<RequestMappingInfo, HandlerMethod> handlers = new LinkedHashMap<>();
    handlers.put(
        info("/v1/console/organizations/{organizationId}", RequestMethod.GET),
        handler("organizationRoute"));
    handlers.put(
        info("/v1/console/projects/{projectId}", RequestMethod.GET), handler("projectRoute"));
    handlers.put(
        info("/v1/console/organizations", RequestMethod.GET), handler("authenticatedRoute"));
    handlers.put(info("/v1/console/me", RequestMethod.GET), handler("me"));
    return handlers;
  }

  private ConsolePermissionCoverageValidator validatorFor(
      Map<RequestMappingInfo, HandlerMethod> handlers) {
    when(beans.getBeansOfType(RequestMappingHandlerMapping.class))
        .thenReturn(Map.of("requestMappingHandlerMapping", mapping));
    when(mapping.getHandlerMethods()).thenReturn(handlers);
    return new ConsolePermissionCoverageValidator(beans);
  }

  private static RequestMappingInfo info(String path, RequestMethod method) {
    return RequestMappingInfo.paths(path).methods(method).build();
  }

  private static HandlerMethod handler(String name) {
    try {
      return new HandlerMethod(new Handlers(), Handlers.class.getMethod(name));
    } catch (NoSuchMethodException missing) {
      throw new IllegalStateException(missing);
    }
  }
}
