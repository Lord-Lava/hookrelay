package com.hookrelay.project.domain;

import java.util.Locale;
import java.util.Optional;

/**
 * A project's environment ({@code projects.environment}, V1's CHECK; {@code docs/AUTH_PLAN.md} step
 * A.5). The database and the console API spell it in lower case ({@link #databaseValue()}).
 */
public enum Environment {
  DEVELOPMENT,
  STAGING,
  PRODUCTION;

  /** The lower-case spelling of the database and the console API, for example {@code staging}. */
  public String databaseValue() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** The environment {@code value} spells exactly in lower case, or empty for anything else. */
  public static Optional<Environment> parse(String value) {
    if (value == null) {
      return Optional.empty();
    }
    for (Environment environment : values()) {
      if (environment.databaseValue().equals(value)) {
        return Optional.of(environment);
      }
    }
    return Optional.empty();
  }

  /**
   * The environment a stored {@code projects.environment} names.
   *
   * @throws IllegalStateException for any other value: the column's CHECK allows only the three
   *     lower-case names, so another value is a corrupt row, not input
   */
  public static Environment fromDatabase(String value) {
    return parse(value)
        .orElseThrow(
            () -> new IllegalStateException("Unknown project environment in the database"));
  }
}
