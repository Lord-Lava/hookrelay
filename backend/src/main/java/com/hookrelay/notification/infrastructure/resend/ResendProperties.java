package com.hookrelay.notification.infrastructure.resend;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Locale;

/**
 * The Resend adapter's settings ({@code hookrelay.notification.email.resend.*}, {@code
 * docs/EMAIL_PLAN.md} Section 11, decision D-E17). Bound as a component of {@code
 * NotificationEmailProperties}, whose prefix refuses unknown keys. Invalid values fail start-up;
 * messages name properties, never values. {@link #toString()} never includes the API key.
 *
 * @param baseUrl the API origin (default {@value #DEFAULT_BASE_URL}): an {@code https} URI with a
 *     host and without path, query, fragment or user information. Production requires exactly the
 *     default ({@code CFG-EMAIL-RESEND})
 * @param apiKey the API key, a file secret only ({@code
 *     /run/secrets/hookrelay.notification.email.resend.api-key}); blank means not configured
 * @param connectTimeout TCP connect and TLS handshake bound (default 3 s, 100 ms to 10 s)
 * @param responseTimeout the socket read bound while waiting for and reading the answer (default 10
 *     s, 1 s to 30 s)
 * @param totalTimeout the whole request's bound, enforced by aborting it (default 15 s, at least
 *     {@code responseTimeout}, at most 60 s)
 * @param maxResponseBytes the most bytes of an answer that are read (default 64 KiB, 1 KiB to 1
 *     MiB)
 * @param maxConnections the connection pool's size (default 4, 1 to 16)
 */
public record ResendProperties(
    String baseUrl,
    String apiKey,
    Duration connectTimeout,
    Duration responseTimeout,
    Duration totalTimeout,
    Integer maxResponseBytes,
    Integer maxConnections) {

  /** Resend's API origin (verified 2026-12-12, {@code docs/EMAIL_PLAN.md} Section 17). */
  public static final String DEFAULT_BASE_URL = "https://api.resend.com";

  private static final String PREFIX = "hookrelay.notification.email.resend.";

  public ResendProperties {
    baseUrl = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl(baseUrl.trim());
    apiKey = apiKey == null || apiKey.isBlank() ? null : apiKey.trim();
    connectTimeout =
        within(
            connectTimeout,
            Duration.ofSeconds(3),
            Duration.ofMillis(100),
            Duration.ofSeconds(10),
            "connect-timeout");
    responseTimeout =
        within(
            responseTimeout,
            Duration.ofSeconds(10),
            Duration.ofSeconds(1),
            Duration.ofSeconds(30),
            "response-timeout");
    totalTimeout =
        within(
            totalTimeout,
            Duration.ofSeconds(15),
            responseTimeout,
            Duration.ofSeconds(60),
            "total-timeout");
    maxResponseBytes = within(maxResponseBytes, 64 * 1024, 1024, 1024 * 1024, "max-response-bytes");
    maxConnections = within(maxConnections, 4, 1, 16, "max-connections");
  }

  /** Defaults, not configured. */
  public static ResendProperties defaults() {
    return new ResendProperties(null, null, null, null, null, null, null);
  }

  /** Whether an API key is configured. */
  public boolean configured() {
    return apiKey != null;
  }

  private static String baseUrl(String value) {
    String rule =
        PREFIX
            + "base-url must be an https:// URI with a host and without path, query, fragment"
            + " or user information";
    URI uri;
    try {
      uri = new URI(value);
    } catch (URISyntaxException invalid) {
      throw new IllegalArgumentException(rule, invalid);
    }
    String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
    String path = uri.getRawPath();
    if (!scheme.equals("https")
        || uri.getHost() == null
        || uri.getRawUserInfo() != null
        || uri.getRawQuery() != null
        || uri.getRawFragment() != null
        || (path != null && !path.isEmpty() && !path.equals("/"))) {
      throw new IllegalArgumentException(rule);
    }
    return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
  }

  private static Duration within(
      Duration value, Duration fallback, Duration minimum, Duration maximum, String name) {
    Duration chosen = value == null ? fallback : value;
    if (chosen.compareTo(minimum) < 0 || chosen.compareTo(maximum) > 0) {
      throw new IllegalArgumentException(
          PREFIX + name + " must be from " + minimum + " to " + maximum);
    }
    return chosen;
  }

  private static Integer within(
      Integer value, int fallback, int minimum, int maximum, String name) {
    int chosen = value == null ? fallback : value;
    if (chosen < minimum || chosen > maximum) {
      throw new IllegalArgumentException(
          PREFIX + name + " must be from " + minimum + " to " + maximum);
    }
    return chosen;
  }

  @Override
  public String toString() {
    return "ResendProperties[baseUrl="
        + baseUrl
        + ", apiKey="
        + (apiKey == null ? "<unset>" : "<redacted>")
        + ", connectTimeout="
        + connectTimeout
        + ", responseTimeout="
        + responseTimeout
        + ", totalTimeout="
        + totalTimeout
        + ", maxResponseBytes="
        + maxResponseBytes
        + ", maxConnections="
        + maxConnections
        + "]";
  }
}
