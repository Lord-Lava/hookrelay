package com.hookrelay.config;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.stereotype.Component;

/**
 * Refuses to start when the pool's pgjdbc {@code socketTimeout} is not a whole number of seconds
 * from 0 to {@value DatabaseSocketTimeout#MAX_SECONDS} (defect R9.1-D1): pgjdbc would silently
 * ignore a negative value and overflow a larger one ({@link DatabaseSocketTimeout}). 0, no bound,
 * is legal here for local experiments; production rule CFG-17 refuses it. The message names keys
 * only. The check is skipped, with a WARN, when the {@link DataSource} is not a {@link
 * HikariDataSource}.
 */
@Component
public class DatabaseSocketTimeoutValidator implements InitializingBean {

  private static final Logger LOG = LoggerFactory.getLogger(DatabaseSocketTimeoutValidator.class);

  private final DataSource dataSource;

  public DatabaseSocketTimeoutValidator(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  @Override
  public void afterPropertiesSet() {
    if (!(dataSource instanceof HikariDataSource hikari)) {
      LOG.warn("Database socket timeout not checked: the DataSource is not a HikariDataSource");
      return;
    }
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
