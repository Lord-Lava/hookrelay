package com.hookrelay.testsupport.containers;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import org.testcontainers.containers.Container.ExecResult;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * One PostgreSQL and one RabbitMQ container per test JVM, with per-context isolation.
 *
 * <p>Containers start lazily on first use, under the class lock, and are never managed by the
 * Testcontainers JUnit extension: their lifetime is the JVM, and the Testcontainers Ryuk sidecar
 * removes them when the JVM exits. Callers that need isolation from other test classes obtain their
 * own database ({@link #newDatabase(String)}) and virtual host ({@link #newVhost(String)}); a
 * Spring context or a dispatcher loop must never see another class's rows or queues.
 *
 * <p>The image tags below are the single source of truth for test infrastructure versions.
 */
public final class SharedContainers {

  public static final String POSTGRES_IMAGE = "postgres:18.7-alpine";
  public static final String RABBITMQ_IMAGE = "rabbitmq:4.4.1-management";

  private static final Pattern PREFIX = Pattern.compile("[a-z][a-z0-9]{0,15}");

  /** A database name {@link #uniqueName(String)} generates. */
  private static final Pattern DATABASE_NAME =
      Pattern.compile("hr_[a-z][a-z0-9]{0,15}_[0-9a-f]{8}");

  private static PostgreSQLContainer postgres;
  private static RabbitMQContainer rabbitmq;

  private SharedContainers() {}

  /** Returns the shared PostgreSQL server, starting it on first use. */
  public static synchronized PostgreSQLContainer postgres() {
    if (postgres == null) {
      PostgreSQLContainer container = new PostgreSQLContainer(POSTGRES_IMAGE);
      container.start();
      postgres = container;
    }
    return postgres;
  }

  /** Returns the shared RabbitMQ broker, starting it on first use. */
  public static synchronized RabbitMQContainer rabbitmq() {
    if (rabbitmq == null) {
      RabbitMQContainer container = new RabbitMQContainer(RABBITMQ_IMAGE);
      container.start();
      rabbitmq = container;
    }
    return rabbitmq;
  }

  /**
   * Creates an empty database {@code hr_<prefix>_<8 hex>} on the shared PostgreSQL server.
   *
   * @param prefix lowercase alphanumeric label (1-16 characters, starting with a letter)
   * @return connection details for the new database
   */
  public static IsolatedDatabase newDatabase(String prefix) {
    String name = uniqueName(prefix);
    // The identifier is generated locally from a validated prefix and random hex digits; it is
    // never derived from external input. CREATE DATABASE cannot take a bind parameter.
    administer("CREATE DATABASE " + name, "Could not create test database " + name);
    return database(name);
  }

  /**
   * Creates database {@code hr_<prefix>_<8 hex>} as a copy of {@code template} ({@code CREATE
   * DATABASE ... TEMPLATE}). PostgreSQL copies the template's files block by block, so the copy has
   * the same rows in the same pages and the same planner statistics ({@code pg_statistic} and
   * {@code pg_class} are per-database catalogs). No session may be connected to the template; a
   * session that has just closed is waited for by the server (up to five seconds).
   *
   * @param prefix lowercase alphanumeric label (1-16 characters, starting with a letter)
   * @param template a database of this server created by {@link #newDatabase(String)}
   * @return connection details for the copy
   */
  public static IsolatedDatabase copyDatabase(String prefix, IsolatedDatabase template) {
    String templateName = generatedName(template);
    String name = uniqueName(prefix);
    // Both identifiers are generated names checked against DATABASE_NAME, never external input.
    administer(
        "CREATE DATABASE " + name + " TEMPLATE " + templateName,
        "Could not copy test database " + templateName + " to " + name);
    return database(name);
  }

  /**
   * Drops {@code database}, terminating any session still connected to it ({@code WITH (FORCE)}).
   *
   * @param database a database of this server created by {@link #newDatabase(String)} or {@link
   *     #copyDatabase(String, IsolatedDatabase)}
   */
  public static void dropDatabase(IsolatedDatabase database) {
    String name = generatedName(database);
    administer(
        "DROP DATABASE IF EXISTS " + name + " WITH (FORCE)",
        "Could not drop test database " + name);
  }

  private static String generatedName(IsolatedDatabase database) {
    if (!DATABASE_NAME.matcher(database.name()).matches()) {
      throw new IllegalArgumentException("Not a generated test database name: " + database.name());
    }
    return database.name();
  }

  private static void administer(String sql, String failure) {
    PostgreSQLContainer server = postgres();
    try (Connection admin =
            DriverManager.getConnection(
                server.getJdbcUrl(), server.getUsername(), server.getPassword());
        Statement statement = admin.createStatement()) {
      statement.execute(sql);
    } catch (SQLException exception) {
      throw new IllegalStateException(failure, exception);
    }
  }

  private static IsolatedDatabase database(String name) {
    PostgreSQLContainer server = postgres();
    String jdbcUrl =
        "jdbc:postgresql://"
            + server.getHost()
            + ":"
            + server.getMappedPort(PostgreSQLContainer.POSTGRESQL_PORT)
            + "/"
            + name;
    return new IsolatedDatabase(name, jdbcUrl, server.getUsername(), server.getPassword());
  }

  /**
   * Creates a virtual host {@code hr_<prefix>_<8 hex>} on the shared broker and grants the admin
   * user full permissions on it. Testcontainers' {@link RabbitMQContainer} has no vhost builder, so
   * this runs {@code rabbitmqctl} inside the container and fails on a non-zero exit code.
   *
   * @param prefix lowercase alphanumeric label (1-16 characters, starting with a letter)
   * @return the virtual host name
   */
  public static String newVhost(String prefix) {
    String name = uniqueName(prefix);
    RabbitMQContainer broker = rabbitmq();
    rabbitmqctl(broker, "add_vhost", name);
    rabbitmqctl(broker, "set_permissions", "-p", name, broker.getAdminUsername(), ".*", ".*", ".*");
    return name;
  }

  /**
   * Creates a user {@code hr_<prefix>_<8 hex>} with a random password on the shared broker and
   * grants it full permissions on {@code vhost}. Use it where the broker's default admin
   * credentials ({@code guest}) are not acceptable, such as a {@code prod} profile context.
   *
   * @param prefix lowercase alphanumeric label (1-16 characters, starting with a letter)
   * @param vhost an existing virtual host, usually from {@link #newVhost(String)}
   * @return the new user's credentials
   */
  public static BrokerUser newUser(String prefix, String vhost) {
    String name = uniqueName(prefix);
    byte[] secret = new byte[16];
    ThreadLocalRandom.current().nextBytes(secret);
    String password = HexFormat.of().formatHex(secret);
    RabbitMQContainer broker = rabbitmq();
    rabbitmqctl(broker, "add_user", name, password);
    rabbitmqctl(broker, "set_permissions", "-p", vhost, name, ".*", ".*", ".*");
    return new BrokerUser(name, password);
  }

  /**
   * Applies a RabbitMQ policy to the queues of {@code vhost} whose names match {@code pattern}, as
   * {@code rabbitmqctl set_policy} does on a deployed broker (config/rabbitmq/definitions.json).
   * Testcontainers' {@link RabbitMQContainer} has no policy builder.
   *
   * @param definitionJson the policy definition as JSON, for example {@code {"max-length":1}}
   */
  public static void setQueuePolicy(
      String vhost, String name, String pattern, String definitionJson) {
    rabbitmqctl(
        rabbitmq(),
        "set_policy",
        "-p",
        vhost,
        "--apply-to",
        "queues",
        "--priority",
        "0",
        name,
        pattern,
        definitionJson);
  }

  /** Removes the policy {@code name} of {@code vhost} ({@code rabbitmqctl clear_policy}). */
  public static void clearPolicy(String vhost, String name) {
    rabbitmqctl(rabbitmq(), "clear_policy", "-p", vhost, name);
  }

  /**
   * The name of the policy the broker applies to {@code queue} in {@code vhost} at this moment, or
   * an empty string when none applies. A policy change reaches a queue asynchronously; callers
   * poll.
   *
   * @throws IllegalStateException when the queue does not exist
   */
  public static String queuePolicy(String vhost, String queue) {
    String json =
        rabbitmqctl(
            rabbitmq(), "list_queues", "-p", vhost, "name", "policy", "--formatter", "json");
    for (JsonNode row : JsonMapper.builder().build().readTree(json)) {
      if (queue.equals(row.path("name").asString())) {
        JsonNode policy = row.path("policy");
        return policy.isString() ? policy.asString() : "";
      }
    }
    throw new IllegalStateException("No queue " + queue + " in virtual host " + vhost);
  }

  private static String rabbitmqctl(RabbitMQContainer broker, String... arguments) {
    List<String> command = new ArrayList<>();
    command.add("rabbitmqctl");
    command.addAll(List.of(arguments));
    ExecResult result;
    try {
      result = broker.execInContainer(command.toArray(String[]::new));
    } catch (IOException exception) {
      throw new IllegalStateException("Could not run " + String.join(" ", command), exception);
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "Interrupted running " + String.join(" ", command), exception);
    }
    if (result.getExitCode() != 0) {
      throw new IllegalStateException(
          String.join(" ", command)
              + " failed with exit code "
              + result.getExitCode()
              + ": "
              + result.getStdout()
              + result.getStderr());
    }
    return result.getStdout();
  }

  private static String uniqueName(String prefix) {
    if (prefix == null || !PREFIX.matcher(prefix).matches()) {
      throw new IllegalArgumentException("Prefix must match " + PREFIX.pattern());
    }
    return "hr_" + prefix + "_" + HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextInt());
  }
}
