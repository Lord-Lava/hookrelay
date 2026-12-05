package com.hookrelay.config;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Tomcat connector attributes pinned by HookRelay ({@code hookrelay.http.tomcat.*}; ruling X-08,
 * remediation step R8.1). Spring Boot 4.1.2 has no {@code server.tomcat.*} property for these three
 * attributes, so they are bound here and applied by {@link TomcatHardeningConfiguration}. Every key
 * is required ({@code application.yml} sets all three); an unknown key under the prefix fails
 * startup. Migrate to {@code server.tomcat.*} equivalents if a later Boot release adds them.
 *
 * @param encodedSolidusHandling what Tomcat does with {@code %2F} in a path: {@code reject} (400,
 *     the pinned value), {@code decode} or {@code passthrough}
 * @param allowBackslash whether {@code \} in a path is treated as {@code /} (pinned {@code false})
 * @param allowTrace whether the {@code TRACE} method is allowed (pinned {@code false}: 405)
 */
@ConfigurationProperties(prefix = "hookrelay.http.tomcat", ignoreUnknownFields = false)
public record TomcatHardeningProperties(
    String encodedSolidusHandling, Boolean allowBackslash, Boolean allowTrace) {

  private static final Set<String> SOLIDUS_HANDLING = Set.of("reject", "decode", "passthrough");

  public TomcatHardeningProperties {
    Objects.requireNonNull(
        encodedSolidusHandling, "hookrelay.http.tomcat.encoded-solidus-handling must be set");
    Objects.requireNonNull(allowBackslash, "hookrelay.http.tomcat.allow-backslash must be set");
    Objects.requireNonNull(allowTrace, "hookrelay.http.tomcat.allow-trace must be set");
    encodedSolidusHandling = encodedSolidusHandling.trim().toLowerCase(Locale.ROOT);
    if (!SOLIDUS_HANDLING.contains(encodedSolidusHandling)) {
      throw new IllegalArgumentException(
          "hookrelay.http.tomcat.encoded-solidus-handling must be reject, decode or passthrough");
    }
  }
}
