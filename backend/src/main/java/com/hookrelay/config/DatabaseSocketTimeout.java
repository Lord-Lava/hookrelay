package com.hookrelay.config;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The pgjdbc {@code socketTimeout} of the application pool (defect R9.1-D1, step R3.4 follow-up):
 * where it is configured and which values pgjdbc 42.7.14 honours. pgjdbc applies the setting only
 * when it is greater than 0 and multiplies it by 1000 as an {@code int}, so a negative value
 * silently disables it and a value above {@value #MAX_SECONDS} overflows; {@link
 * DatabaseSocketTimeoutValidator} and production rule CFG-17 ({@link ProductionConfigurationGuard})
 * reject both.
 */
final class DatabaseSocketTimeout {

  /** The pgjdbc connection property. */
  static final String PROPERTY = "socketTimeout";

  /** The configuration key that passes {@link #PROPERTY} to pgjdbc through HikariCP. */
  static final String KEY = "spring.datasource.hikari.data-source-properties." + PROPERTY;

  /** The pool properties map that holds {@link #KEY}. */
  static final String POOL_PROPERTIES = "spring.datasource.hikari.data-source-properties";

  /** The environment variable {@code application.yml} reads {@link #KEY} from. */
  static final String VARIABLE = "DB_SOCKET_TIMEOUT_SECONDS";

  /** Largest bound in whole seconds whose milliseconds still fit an {@code int}. */
  static final int MAX_SECONDS = Integer.MAX_VALUE / 1000;

  private DatabaseSocketTimeout() {}

  /**
   * The configured value: a {@code socketTimeout} parameter of the JDBC URL, which pgjdbc lets win
   * over connection properties (the last one if repeated), otherwise the pool property.
   *
   * @param jdbcUrl the pool's JDBC URL, or {@code null}
   * @param poolProperties the pool's driver properties
   * @return the configured text, empty when neither sets it
   */
  static Optional<String> configured(String jdbcUrl, Map<?, ?> poolProperties) {
    Optional<String> fromUrl = urlParameter(jdbcUrl);
    if (fromUrl.isPresent()) {
      return fromUrl;
    }
    Object value = poolProperties.get(PROPERTY);
    return value == null ? Optional.empty() : Optional.of(value.toString());
  }

  /**
   * Parses the same text pgjdbc receives, without trimming it.
   *
   * @param text the configured value
   * @param minimum the smallest accepted value (0 accepts "no bound")
   * @return the bound in whole seconds when {@code text} is an integer from {@code minimum} to
   *     {@value #MAX_SECONDS}, otherwise empty
   */
  static OptionalInt seconds(String text, int minimum) {
    try {
      int seconds = Integer.parseInt(text);
      return seconds >= minimum && seconds <= MAX_SECONDS
          ? OptionalInt.of(seconds)
          : OptionalInt.empty();
    } catch (NumberFormatException notAnInteger) {
      return OptionalInt.empty();
    }
  }

  private static Optional<String> urlParameter(String jdbcUrl) {
    if (jdbcUrl == null || jdbcUrl.indexOf('?') < 0) {
      return Optional.empty();
    }
    String found = null;
    for (String parameter : jdbcUrl.substring(jdbcUrl.indexOf('?') + 1).split("&")) {
      String[] pair = parameter.split("=", 2);
      if (pair.length == 2 && PROPERTY.equals(pair[0])) {
        found = URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
      }
    }
    return Optional.ofNullable(found);
  }
}
