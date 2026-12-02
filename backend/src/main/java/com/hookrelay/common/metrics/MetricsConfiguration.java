package com.hookrelay.common.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.config.MeterFilter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.micrometer.metrics.autoconfigure.MeterRegistryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Cardinality backstops of the metrics catalogue (ADR-022). Every tag value of a {@code
 * hookrelay.*} meter comes from a closed set by construction ({@link HookRelayMeters}); these
 * filters catch a programming error that would put an unbounded value into a tag. For each
 * catalogue meter and each of {@code error_code}, {@code reason} and {@code status_class},
 * Micrometer's {@link MeterFilter#maximumAllowableTags} lets at most {@link #TAG_VALUE_LIMITS}
 * distinct values through and denies the meter of any further value, with one WARN per meter and
 * key that names them but never the value.
 *
 * <p>The bounds apply per meter name, not across all {@code hookrelay.*} meters: {@code
 * maximumAllowableTags} keeps one set of observed values per filter, and the catalogue's {@code
 * reason} vocabularies together (fan-out, retention, outbox and delivery reasons) exceed 32, while
 * each meter's own stays below it.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MetricsSamplerProperties.class)
public class MetricsConfiguration {

  /** Most distinct values per catalogue meter and bounded tag key. */
  static final Map<String, Integer> TAG_VALUE_LIMITS =
      Map.of(
          HookRelayMeters.ERROR_CODE,
          64,
          HookRelayMeters.REASON,
          32,
          HookRelayMeters.STATUS_CLASS,
          8);

  private static final Logger LOG = LoggerFactory.getLogger(MetricsConfiguration.class);

  @Bean
  MeterRegistryCustomizer<MeterRegistry> hookrelayTagValueBounds() {
    return registry -> tagValueBounds().forEach(registry.config()::meterFilter);
  }

  /** One bounding filter per catalogue meter name and bounded tag key. */
  static List<MeterFilter> tagValueBounds() {
    List<MeterFilter> filters = new ArrayList<>();
    for (String name : HookRelayMeters.METER_NAMES.stream().sorted().toList()) {
      TAG_VALUE_LIMITS.forEach((key, limit) ->
          filters.add(
              MeterFilter.forMeters(
                  id -> id.getName().equals(name),
                  MeterFilter.maximumAllowableTags(name, key, limit, denyAndWarn(name, key)))));
    }
    return filters;
  }

  private static MeterFilter denyAndWarn(String name, String key) {
    AtomicBoolean warned = new AtomicBoolean();
    return MeterFilter.deny(id -> {
      if (warned.compareAndSet(false, true)) {
        LOG.warn(
            "Meter {} denied: tag {} exceeded its bound of {} distinct values; the emitter must"
                + " use the catalogue's bounded vocabulary",
            name,
            key,
            TAG_VALUE_LIMITS.get(key));
      }
      return true;
    });
  }
}
