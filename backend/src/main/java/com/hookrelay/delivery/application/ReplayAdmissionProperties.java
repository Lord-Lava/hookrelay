package com.hookrelay.delivery.application;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The replay quota ({@code hookrelay.replay.*}, ADR-020): at most {@code requests} replay requests
 * per project in each fixed window of {@code windowSeconds}, counted in PostgreSQL across all
 * instances. A null value takes the default shown; an invalid value or an unknown key under the
 * prefix fails startup.
 *
 * @param requests replay requests admitted per project and window (default 10), 1 to 1000
 * @param windowSeconds length of the window in seconds (default 60), 1 to 3600
 */
@ConfigurationProperties(prefix = "hookrelay.replay", ignoreUnknownFields = false)
public record ReplayAdmissionProperties(Integer requests, Integer windowSeconds) {

  public ReplayAdmissionProperties {
    requests = requests == null ? 10 : requests;
    windowSeconds = windowSeconds == null ? 60 : windowSeconds;
    if (requests < 1 || requests > 1000) {
      throw new IllegalArgumentException("hookrelay.replay.requests must be from 1 to 1000");
    }
    if (windowSeconds < 1 || windowSeconds > 3600) {
      throw new IllegalArgumentException("hookrelay.replay.window-seconds must be from 1 to 3600");
    }
  }
}
