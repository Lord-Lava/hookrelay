package com.hookrelay.resilience;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * A test-only gate that holds the fan-out transaction inside a statement: a trigger on {@code
 * event_fanouts}, created in the context's own database, makes every fan-out insert wait for a
 * shared advisory lock that a second session holds exclusively while the gate is closed. The
 * trigger function runs with {@code SET lock_timeout = 0}, so the fan-out's {@code SET LOCAL
 * lock_timeout = '2s'} does not bound the wait; its 10 s statement and transaction timeouts still
 * do. Advisory locks are scoped to the database, so contexts do not interfere.
 *
 * <p>Tests call {@link #install()} before and {@link #remove()} after each test; {@link #close()}
 * returns the session holding the lock (commit or close it to open the gate), and {@link
 * #waiting()} counts the sessions waiting at the gate, so a test can prove that the listener is
 * blocked inside a statement before it injects a fault.
 */
final class FanoutGate {

  private final JdbcTemplate jdbc;
  private final DataSource dataSource;
  private final long key;

  FanoutGate(JdbcTemplate jdbc, DataSource dataSource, long key) {
    this.jdbc = jdbc;
    this.dataSource = dataSource;
    this.key = key;
  }

  void install() {
    jdbc.execute(
        """
        CREATE OR REPLACE FUNCTION r91_fanout_gate() RETURNS trigger LANGUAGE plpgsql
        SET lock_timeout = 0 AS $$
        BEGIN
          PERFORM pg_advisory_xact_lock_shared(%d);
          RETURN NEW;
        END
        $$
        """
            .formatted(key));
    jdbc.execute(
        """
        CREATE OR REPLACE TRIGGER r91_fanout_gate BEFORE INSERT ON event_fanouts
        FOR EACH ROW EXECUTE FUNCTION r91_fanout_gate()
        """);
  }

  void remove() {
    jdbc.execute("DROP TRIGGER IF EXISTS r91_fanout_gate ON event_fanouts");
    jdbc.execute("DROP FUNCTION IF EXISTS r91_fanout_gate()");
  }

  /** A session holding the gate's lock exclusively; commit or close it to open the gate. */
  Connection close() throws SQLException {
    Connection blocking = dataSource.getConnection();
    try {
      blocking.setAutoCommit(false);
      try (PreparedStatement lock = blocking.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
        lock.setLong(1, key);
        lock.executeQuery().close();
      }
    } catch (SQLException | RuntimeException failure) {
      try {
        blocking.close();
      } catch (SQLException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
    return blocking;
  }

  /** Sessions of this database, other than the caller's, waiting for an advisory lock. */
  long waiting() {
    return jdbc.queryForObject(
        """
        SELECT count(*) FROM pg_stat_activity
        WHERE datname = current_database() AND wait_event_type = 'Lock'
          AND wait_event = 'advisory' AND pid <> pg_backend_pid()
        """,
        Long.class);
  }
}
