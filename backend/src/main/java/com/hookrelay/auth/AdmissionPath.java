package com.hookrelay.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.http.server.PathContainer.Element;
import org.springframework.http.server.PathContainer.PathSegment;
import org.springframework.http.server.PathContainer.Separator;
import org.springframework.http.server.RequestPath;

/**
 * Resolves the path that admission decisions are made on (ADR-016).
 *
 * <p>{@link HttpServletRequest#getRequestURI()} is the raw request-target, while Spring MVC routes
 * on the percent-decoded segments with {@code ;parameters} removed. A decision taken on the raw
 * string can therefore be bypassed ({@code /v1;x/events}, {@code /%76%31/events}). This class
 * parses the request with {@link RequestPath#parse(String, String)}, the parser {@code
 * DispatcherServlet} uses for {@code PathPattern} matching, so the admission filters see the same
 * segments the router matches.
 *
 * <p>A request-target that is not in canonical form is {@link Rejected} instead of normalized:
 * malformed escapes or a context-path mismatch, an empty segment ({@code //} or a segment holding
 * only {@code ;parameters}), a {@code .} or {@code ..} segment (also when percent-encoded), and a
 * decoded segment containing {@code /}, {@code \} or an ISO control character. The rules apply to
 * the whole path, context path included. {@code UrlPathHelper} is deliberately not used: it
 * collapses {@code //} silently, which would hide exactly the shapes this class must reject.
 */
public final class AdmissionPath {

  private static final Set<String> UNAUTHENTICATED_PROBE_PATHS =
      Set.of("/actuator/health", "/actuator/health/liveness", "/actuator/health/readiness");

  private AdmissionPath() {}

  /** Outcome of {@link #resolve(HttpServletRequest)}. */
  public sealed interface Decision permits Resolved, Rejected {}

  /**
   * The request-target is canonical.
   *
   * @param path the decoded path within the application without {@code ;parameters}, for example
   *     {@code /v1/events}; {@code /} for the application root; a trailing slash is preserved
   */
  public record Resolved(String path) implements Decision {
    public Resolved {
      Objects.requireNonNull(path, "path");
    }
  }

  /**
   * The request-target is not canonical and must be answered with 400.
   *
   * @param reason a fixed code that is safe to log (the raw path is not)
   */
  public record Rejected(Reason reason) implements Decision {
    public Rejected {
      Objects.requireNonNull(reason, "reason");
    }
  }

  /** Why a request-target was rejected. */
  public enum Reason {
    /** Malformed percent-encoding, or the request URI does not start with the context path. */
    MALFORMED_PATH,
    /** Two consecutive separators, or a segment that consists only of {@code ;parameters}. */
    EMPTY_SEGMENT,
    /** A {@code .} or {@code ..} segment after decoding. */
    DOT_SEGMENT,
    /** A decoded segment contains {@code /}, {@code \} or an ISO control character. */
    ENCODED_SEPARATOR_OR_CONTROL
  }

  /** Resolves the request's path within the application, or rejects a non-canonical target. */
  public static Decision resolve(HttpServletRequest request) {
    RequestPath requestPath;
    try {
      requestPath = RequestPath.parse(request.getRequestURI(), request.getContextPath());
    } catch (IllegalArgumentException | IllegalStateException malformed) {
      return new Rejected(Reason.MALFORMED_PATH);
    }
    List<Element> elements = requestPath.elements();
    int applicationStart = requestPath.contextPath().elements().size();
    StringBuilder path = new StringBuilder();
    Element previous = null;
    for (int index = 0; index < elements.size(); index++) {
      Element element = elements.get(index);
      Optional<Reason> violation = violation(previous, element);
      if (violation.isPresent()) {
        return new Rejected(violation.get());
      }
      if (index >= applicationStart) {
        path.append(element instanceof PathSegment segment ? segment.valueToMatch() : "/");
      }
      previous = element;
    }
    return new Resolved(path.isEmpty() ? "/" : path.toString());
  }

  /**
   * Returns whether a request may skip authentication: {@code GET} or {@code HEAD} on exactly one
   * of the three health probe paths (case-sensitive, no prefixes, no trailing slash).
   *
   * @param method the request method
   * @param path a {@link Resolved#path()}
   */
  public static boolean isUnauthenticatedProbe(String method, String path) {
    return ("GET".equals(method) || "HEAD".equals(method))
        && UNAUTHENTICATED_PROBE_PATHS.contains(path);
  }

  private static Optional<Reason> violation(Element previous, Element element) {
    if (element instanceof PathSegment segment) {
      return segmentViolation(segment.valueToMatch());
    }
    if (element instanceof Separator && previous instanceof Separator) {
      return Optional.of(Reason.EMPTY_SEGMENT);
    }
    return Optional.empty();
  }

  private static Optional<Reason> segmentViolation(String value) {
    if (value.isEmpty()) {
      return Optional.of(Reason.EMPTY_SEGMENT);
    }
    if (".".equals(value) || "..".equals(value)) {
      return Optional.of(Reason.DOT_SEGMENT);
    }
    for (int index = 0; index < value.length(); index++) {
      char character = value.charAt(index);
      if (character == '/' || character == '\\' || Character.isISOControl(character)) {
        return Optional.of(Reason.ENCODED_SEPARATOR_OR_CONTROL);
      }
    }
    return Optional.empty();
  }
}
