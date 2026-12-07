package com.hookrelay.organization.api;

import com.hookrelay.auth.console.AllowUnverifiedEmail;
import com.hookrelay.console.ConsolePermission;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Default deny for console routes ({@code docs/AUTH_PLAN.md} Section 5.6, step A.3; ADR-030): once
 * every singleton exists, every handler method that a {@link RequestMappingHandlerMapping} maps
 * under {@code /v1/console} must carry {@link ConsolePermission}, or start-up fails with the list
 * of offending methods. It also checks that:
 *
 * <ul>
 *   <li>an {@code ORGANIZATION}-scoped handler's every console pattern has the path variable {@code
 *       organizationId}, a {@code PROJECT}-scoped one {@code projectId} (the interceptor reads it),
 *       and neither has the other scope's selector, which the interceptor would not authorize and a
 *       handler binding it would use unchecked;
 *   <li>an {@code AUTHENTICATED} handler has neither, because a selector must never be honoured
 *       without the membership lookup;
 *   <li>{@link AllowUnverifiedEmail} appears only on {@code GET} and {@code DELETE /v1/console/me}
 *       (step A.2, H.5).
 * </ul>
 *
 * <p>A new console route therefore cannot be added without an explicit permission. Exists only with
 * the console enabled ({@code ConsoleConfiguration}).
 */
public class ConsolePermissionCoverageValidator implements SmartInitializingSingleton {

  /** The console's path prefix. */
  static final String CONSOLE_PATH = "/v1/console";

  /** The one path whose handlers may allow an unverified email. */
  static final String ME_PATH = "/v1/console/me";

  private static final Set<RequestMethod> ME_METHODS =
      Set.of(RequestMethod.GET, RequestMethod.DELETE);

  private final ListableBeanFactory beans;

  public ConsolePermissionCoverageValidator(ListableBeanFactory beans) {
    this.beans = beans;
  }

  @Override
  public void afterSingletonsInstantiated() {
    List<String> violations = new ArrayList<>();
    for (RequestMappingHandlerMapping mapping :
        beans.getBeansOfType(RequestMappingHandlerMapping.class).values()) {
      violations.addAll(violations(mapping.getHandlerMethods()));
    }
    if (!violations.isEmpty()) {
      throw new IllegalStateException(
          "Console handlers fail the permission coverage check (default deny, docs/AUTH_PLAN.md"
              + " step A.3): "
              + String.join("; ", violations));
    }
  }

  /** Every violation among {@code handlers}, sorted, naming the method and the rule. */
  static List<String> violations(Map<RequestMappingInfo, HandlerMethod> handlers) {
    List<String> violations = new ArrayList<>();
    handlers.entrySet().stream()
        .sorted(Comparator.comparing(entry -> name(entry.getValue())))
        .forEach(entry -> check(entry.getKey(), entry.getValue(), violations));
    return violations;
  }

  private static void check(RequestMappingInfo info, HandlerMethod handler, List<String> found) {
    List<String> patterns = info.getPatternValues().stream().filter(p -> console(p)).toList();
    if (patterns.isEmpty()) {
      return;
    }
    String name = name(handler);
    if (handler.hasMethodAnnotation(AllowUnverifiedEmail.class)
        && !(patterns.stream().allMatch(ME_PATH::equals)
            && !info.getMethodsCondition().getMethods().isEmpty()
            && ME_METHODS.containsAll(info.getMethodsCondition().getMethods()))) {
      found.add(name + " allows an unverified email outside GET and DELETE " + ME_PATH);
    }
    ConsolePermission permission = handler.getMethodAnnotation(ConsolePermission.class);
    if (permission == null) {
      found.add(name + " has no @ConsolePermission");
      return;
    }
    switch (permission.scope()) {
      case ORGANIZATION -> {
        requireVariable(name, patterns, ConsolePermissionInterceptor.ORGANIZATION_ID, found);
        forbidVariable(name, patterns, ConsolePermissionInterceptor.PROJECT_ID, found);
      }
      case PROJECT -> {
        requireVariable(name, patterns, ConsolePermissionInterceptor.PROJECT_ID, found);
        forbidVariable(name, patterns, ConsolePermissionInterceptor.ORGANIZATION_ID, found);
      }
      case AUTHENTICATED -> {
        if (patterns.stream()
            .anyMatch(pattern ->
                hasVariable(pattern, ConsolePermissionInterceptor.ORGANIZATION_ID)
                    || hasVariable(pattern, ConsolePermissionInterceptor.PROJECT_ID))) {
          found.add(
              name + " is AUTHENTICATED but its path has an organization or project selector");
        }
      }
    }
  }

  private static void requireVariable(
      String name, List<String> patterns, String variable, List<String> found) {
    if (!patterns.stream().allMatch(pattern -> hasVariable(pattern, variable))) {
      found.add(name + " needs the path variable {" + variable + "} for its scope");
    }
  }

  private static void forbidVariable(
      String name, List<String> patterns, String variable, List<String> found) {
    if (patterns.stream().anyMatch(pattern -> hasVariable(pattern, variable))) {
      found.add(
          name + " must not have the path variable {" + variable + "}, another scope's selector");
    }
  }

  private static boolean hasVariable(String pattern, String variable) {
    return Pattern.compile("\\{" + variable + "(:[^}]*)?}").matcher(pattern).find();
  }

  private static boolean console(String pattern) {
    return pattern.equals(CONSOLE_PATH) || pattern.startsWith(CONSOLE_PATH + "/");
  }

  private static String name(HandlerMethod handler) {
    return handler.getBeanType().getName() + "#" + handler.getMethod().getName();
  }
}
