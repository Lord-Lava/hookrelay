package com.hookrelay.common.metrics;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings of the delivery queue sampler ({@code hookrelay.metrics.sampler.*}, ADR-022). A null
 * value takes the default shown; an invalid value or an unknown key under the prefix fails startup.
 *
 * @param enabled whether the sampler runs on an instance with the dispatcher enabled (default
 *     {@code true}); read by the sampler's condition, bound here so the key is validated
 * @param interval pause between two samples (default 30 s), 1 s to 10 min
 */
@ConfigurationProperties(prefix = "hookrelay.metrics.sampler", ignoreUnknownFields = false)
public record MetricsSamplerProperties(Boolean enabled, Duration interval) {

  static final Duration MIN_INTERVAL = Duration.ofSeconds(1);
  static final Duration MAX_INTERVAL = Duration.ofMinutes(10);

  public MetricsSamplerProperties {
    enabled = enabled == null || enabled;
    interval = interval == null ? Duration.ofSeconds(30) : interval;
    if (interval.compareTo(MIN_INTERVAL) < 0 || interval.compareTo(MAX_INTERVAL) > 0) {
      throw new IllegalArgumentException(
          "hookrelay.metrics.sampler.interval must be from 1s to 10m");
    }
  }

  /** The defaults of every setting. */
  public static MetricsSamplerProperties defaults() {
    return new MetricsSamplerProperties(null, null);
  }
}
