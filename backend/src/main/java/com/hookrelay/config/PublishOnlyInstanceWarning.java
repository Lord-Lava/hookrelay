package com.hookrelay.config;

import com.hookrelay.delivery.application.FanoutProperties;
import com.hookrelay.outbox.OutboxProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

/**
 * Logs one WARN at startup when this instance publishes to RabbitMQ but does not consume (audit
 * M-15): {@code hookrelay.outbox.enabled=true} with {@code hookrelay.fanout.enabled=false}, the
 * default configuration. Unless another instance consumes {@code hookrelay.events.ingested.v1},
 * messages accumulate in the queue until its {@code hookrelay-events} policy bound (ADR-021
 * addendum) makes the broker reject publishes, and accepted events then wait in the outbox.
 * Refusing such an instance in production is remediation step R8.1.
 */
@Component
public class PublishOnlyInstanceWarning implements InitializingBean {

  static final String WARNING =
      "hookrelay.outbox.enabled=true and hookrelay.fanout.enabled=false: this instance publishes"
          + " events to RabbitMQ but does not consume them; unless another instance consumes"
          + " hookrelay.events.ingested.v1, the queue fills up to its policy bound and accepted"
          + " events then wait in the outbox";

  private static final Logger LOG = LoggerFactory.getLogger(PublishOnlyInstanceWarning.class);

  private final boolean publishOnly;

  public PublishOnlyInstanceWarning(OutboxProperties outbox, FanoutProperties fanout) {
    publishOnly = outbox.enabled() && !fanout.enabled();
  }

  @Override
  public void afterPropertiesSet() {
    if (publishOnly) {
      LOG.warn(WARNING);
    }
  }
}
