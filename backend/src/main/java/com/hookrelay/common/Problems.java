package com.hookrelay.common;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;

/**
 * Builds the one RFC 9457 problem shape HookRelay returns from controllers ({@code
 * ApiExceptionHandler}) and servlet filters ({@link ProblemResponseWriter}): {@code type} {@code
 * about:blank} (or, for the problems the product plans introduce, a typed {@link ProblemTypes}
 * URN), {@code title} the status reason phrase, {@code status}, {@code detail} and a {@code
 * timestamp} property.
 */
public final class Problems {

  static final String TIMESTAMP = "timestamp";

  private static final URI ABOUT_BLANK = URI.create("about:blank");

  private Problems() {}

  /**
   * @param detail a client-safe explanation; never include secrets, keys or raw request data
   */
  public static ProblemDetail of(HttpStatusCode status, String detail) {
    return complete(ProblemDetail.forStatusAndDetail(status, detail));
  }

  /**
   * A problem with a typed {@code type} ({@link ProblemTypes}, decision D-A13).
   *
   * @param detail a client-safe explanation; never include secrets, keys or raw request data
   */
  public static ProblemDetail of(HttpStatusCode status, URI type, String detail) {
    ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
    problem.setType(type);
    return complete(problem);
  }

  /** Fills in {@code type}, {@code title} and {@code timestamp} where they are not already set. */
  public static ProblemDetail complete(ProblemDetail problem) {
    if (problem.getType() == null) {
      problem.setType(ABOUT_BLANK);
    }
    if (problem.getTitle() == null) {
      HttpStatus status = HttpStatus.resolve(problem.getStatus());
      if (status != null) {
        problem.setTitle(status.getReasonPhrase());
      }
    }
    Map<String, Object> properties = problem.getProperties();
    if (properties == null || !properties.containsKey(TIMESTAMP)) {
      problem.setProperty(TIMESTAMP, Instant.now());
    }
    return problem;
  }
}
