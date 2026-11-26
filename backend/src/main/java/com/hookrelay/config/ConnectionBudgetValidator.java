package com.hookrelay.config;

import com.hookrelay.delivery.application.DeliveryDispatcherProperties;
import com.hookrelay.delivery.application.FanoutProperties;
import com.zaxxer.hikari.HikariDataSource;
import java.util.Optional;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.task.TaskSchedulingProperties;
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties;
import org.springframework.stereotype.Component;

/**
 * Refuses to start when the Hikari pool cannot serve the background components plus a floor for
 * HTTP requests (audit M-32). The budget, documented in {@code application.yml} and {@code
 * docs/PHASE_3_DELIVERY_ENGINE.md} section 8:
 *
 * <pre>
 * maximum-pool-size >= scheduler threads                      (spring.task.scheduling.pool.size)
 *                    + fan-out listeners                      (hookrelay.fanout.concurrency)
 *                    + min(delivery workers, {@value #WORKER_RESERVE_CAP})
 *                                                             (dispatcher.max-concurrent-claims)
 *                    + web floor {@value #WEB_FLOOR}
 * </pre>
 *
 * <p>Each scheduler thread and fan-out listener holds at most one connection at a time. Delivery
 * workers use a connection only for short transactions around the HTTP exchange, so at most {@value
 * #WORKER_RESERVE_CAP} are reserved. A component that is switched off reserves nothing: the fan-out
 * listeners when {@code hookrelay.fanout.enabled=false}, the workers when the dispatcher is
 * disabled (its properties bean then does not exist, hence the {@link ObjectProvider}).
 *
 * <p>More Tomcat request threads than twice the pool is legal but logged at WARN: under contention
 * such requests wait up to {@code connection-timeout} and are then answered with {@code 503}. The
 * check is skipped, with a WARN, when the {@link DataSource} is not a {@link HikariDataSource}.
 * Messages name configuration keys and values only.
 */
@Component
public class ConnectionBudgetValidator implements InitializingBean {

  /** Connections kept for HTTP requests after every background reservation. */
  static final int WEB_FLOOR = 4;

  /** Most delivery workers that reserve a connection; HTTP time dominates an attempt. */
  static final int WORKER_RESERVE_CAP = 8;

  /** Pool size when the {@link DataSource} is not Hikari: the check is skipped. */
  static final int UNKNOWN_POOL_SIZE = 0;

  private static final Logger LOG = LoggerFactory.getLogger(ConnectionBudgetValidator.class);

  private final int poolSize;
  private final int schedulerThreads;
  private final int fanoutListeners;
  private final int deliveryWorkers;
  private final int tomcatThreads;

  /**
   * Reads the budget inputs from the application's configuration.
   *
   * @param dataSource the application's pool
   * @param scheduling scheduler pool settings
   * @param fanout fan-out listener settings
   * @param dispatcher dispatcher settings; absent when the dispatcher is disabled
   * @param tomcat Tomcat settings; absent when the application is not a servlet web application
   */
  @Autowired
  public ConnectionBudgetValidator(
      DataSource dataSource,
      TaskSchedulingProperties scheduling,
      FanoutProperties fanout,
      ObjectProvider<DeliveryDispatcherProperties> dispatcher,
      ObjectProvider<TomcatServerProperties> tomcat) {
    this(
        poolSize(dataSource),
        scheduling.getPool().getSize(),
        fanout.enabled() ? fanout.concurrency() : 0,
        Optional.ofNullable(dispatcher.getIfAvailable())
            .filter(DeliveryDispatcherProperties::enabled)
            .map(DeliveryDispatcherProperties::maxConcurrentClaims)
            .orElse(0),
        Optional.ofNullable(tomcat.getIfAvailable())
            .map(properties -> properties.getThreads().getMax())
            .orElse(0));
  }

  /**
   * Budget inputs as plain values; a disabled component passes 0.
   *
   * @param poolSize Hikari {@code maximum-pool-size}, or {@link #UNKNOWN_POOL_SIZE}
   * @param schedulerThreads {@code spring.task.scheduling.pool.size}
   * @param fanoutListeners {@code hookrelay.fanout.concurrency}, 0 when fan-out is disabled
   * @param deliveryWorkers {@code hookrelay.delivery.dispatcher.max-concurrent-claims}, 0 when the
   *     dispatcher is disabled
   * @param tomcatThreads {@code server.tomcat.threads.max}, 0 without an embedded Tomcat
   */
  ConnectionBudgetValidator(
      int poolSize,
      int schedulerThreads,
      int fanoutListeners,
      int deliveryWorkers,
      int tomcatThreads) {
    this.poolSize = poolSize;
    this.schedulerThreads = schedulerThreads;
    this.fanoutListeners = fanoutListeners;
    this.deliveryWorkers = deliveryWorkers;
    this.tomcatThreads = tomcatThreads;
  }

  @Override
  public void afterPropertiesSet() {
    if (poolSize == UNKNOWN_POOL_SIZE) {
      LOG.warn("Connection budget not checked: the DataSource is not a HikariDataSource");
      return;
    }
    check().ifPresent(warning -> LOG.warn("{}", warning));
  }

  /**
   * Applies the budget.
   *
   * @return the thread-count warning, if one applies
   * @throws IllegalStateException when the pool is smaller than the budget
   */
  Optional<String> check() {
    int workerReserve = Math.min(deliveryWorkers, WORKER_RESERVE_CAP);
    int required = schedulerThreads + fanoutListeners + workerReserve + WEB_FLOOR;
    if (poolSize < required) {
      throw new IllegalStateException(
          ("Invalid connection budget: spring.datasource.hikari.maximum-pool-size"
                  + " (DB_POOL_MAX_SIZE) is %d but must be at least %d ="
                  + " spring.task.scheduling.pool.size (%d)"
                  + " + hookrelay.fanout.concurrency (%d; 0 when fan-out is disabled)"
                  + " + min(hookrelay.delivery.dispatcher.max-concurrent-claims (%d; 0 when the"
                  + " dispatcher is disabled), %d) + web floor (%d)")
              .formatted(
                  poolSize,
                  required,
                  schedulerThreads,
                  fanoutListeners,
                  deliveryWorkers,
                  WORKER_RESERVE_CAP,
                  WEB_FLOOR));
    }
    if (tomcatThreads > 2 * poolSize) {
      return Optional.of(
          ("server.tomcat.threads.max (HTTP_MAX_THREADS) is %d, more than twice"
                  + " spring.datasource.hikari.maximum-pool-size (DB_POOL_MAX_SIZE) %d: under"
                  + " database contention requests wait up to"
                  + " spring.datasource.hikari.connection-timeout and are then answered with 503")
              .formatted(tomcatThreads, poolSize));
    }
    return Optional.empty();
  }

  private static int poolSize(DataSource dataSource) {
    // Hikari defaults maximum-pool-size to 10 and rejects values below 1.
    return dataSource instanceof HikariDataSource hikari
        ? hikari.getMaximumPoolSize()
        : UNKNOWN_POOL_SIZE;
  }
}
