package com.hookrelay.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.stereotype.Component;

/**
 * Refuses to start when the pool's pgjdbc {@code socketTimeout} is not a whole number of seconds
 * from 0 to {@value DatabaseSocketTimeout#MAX_SECONDS} (defect R9.1-D1): pgjdbc would silently
 * ignore a negative value and overflow a larger one ({@link DatabaseSocketTimeout}). 0, no bound,
 * is legal here for local experiments; production rule CFG-17 refuses it. The message names keys
 * only.
 *
 * <p>The check runs on the {@link HikariDataSource} bean right after Spring Boot has bound {@code
 * spring.datasource.hikari.*} to it, and before the bean is handed to anyone: HikariCP opens no
 * connection until its first {@code getConnection()}, so a refused value stops startup before the
 * pool connects and before Flyway migrates. A bean post-processor checks the values the pool really
 * uses (including a {@code socketTimeout} in the JDBC URL); it is {@link PriorityOrdered} and has
 * no dependencies, so it is registered before any other post-processor could create the data
 * source.
 */
@Component
public class DatabaseSocketTimeoutValidator implements BeanPostProcessor, PriorityOrdered {

  @Override
  public Object postProcessAfterInitialization(Object bean, String beanName) {
    if (bean instanceof HikariDataSource hikari) {
      validate(hikari);
    }
    return bean;
  }

  @Override
  public int getOrder() {
    return Ordered.LOWEST_PRECEDENCE;
  }

  private static void validate(HikariDataSource hikari) {
    DatabaseSocketTimeout.configured(hikari.getJdbcUrl(), hikari.getDataSourceProperties())
        .filter(value -> DatabaseSocketTimeout.seconds(value, 0).isEmpty())
        .ifPresent(invalid -> {
          throw new IllegalStateException(
              "%s (%s), or %s in spring.datasource.url, must be a whole number of seconds from 0 to %d"
                  .formatted(
                      DatabaseSocketTimeout.KEY,
                      DatabaseSocketTimeout.VARIABLE,
                      DatabaseSocketTimeout.PROPERTY,
                      DatabaseSocketTimeout.MAX_SECONDS));
        });
  }
}
