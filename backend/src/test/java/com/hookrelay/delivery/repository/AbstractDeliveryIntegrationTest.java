package com.hookrelay.delivery.repository;

import com.hookrelay.delivery.application.NoOpDeliveryMutationListener;
import com.hookrelay.delivery.application.RetryPolicyProperties;
import com.hookrelay.delivery.application.RetryScheduler;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.platform.commons.support.AnnotationSupport;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Shared PostgreSQL test harness for delivery integration tests.
 *
 * <p>Centralises the DataSource/JdbcTemplate/TransactionTemplate/Flyway schema bootstrap, the
 * {@link DeliveryStore} construction (with the production retry policy, {@link
 * RetryPolicyProperties#defaults()}), and the organisation/project/event seed data so the migration
 * target and seed schema are defined in one place instead of duplicated across test classes.
 * Subclasses supply endpoint-specific seeding and any mocks or helper services they need.
 *
 * <p>Runs on the JVM-wide shared PostgreSQL server; each test gets its own schema.
 *
 * <p>Seeded fixtures (EXPLAIN gates): a test marked {@link UsesSeededFixture} gets no schema from
 * {@link #setUp()}. It calls {@link #useFixture} instead, which seeds the named fixture once per
 * test class into a template database (migrated like every other schema, with the same identity
 * rows, then the test's seeder and its {@code ANALYZE}) and gives the test a private copy of that
 * template ({@link SharedContainers#copyDatabase}): the same rows, pages and planner statistics as
 * the seeder left, whichever test seeded it and in whatever order the tests run. A test may change
 * its copy freely; the copy is dropped after the test and the templates after the class. Autovacuum
 * is disabled on the template's tables (and so on every copy), so a background vacuum or analyze
 * can never change the statistics between two copies: every copy plans with exactly the statistics
 * of the seeder's own {@code ANALYZE}.
 */
public abstract class AbstractDeliveryIntegrationTest {

  /** The JVM-wide shared PostgreSQL server (started on first use). */
  protected static final PostgreSQLContainer postgres = SharedContainers.postgres();

  /**
   * The Flyway target of every schema of this harness: the per-test schema of {@link #setUp()} and
   * the seeded fixture templates, so the EXPLAIN gates plan against the same schema as every other
   * delivery test.
   */
  private static final String MIGRATION_TARGET = "35";

  /** Seeded fixture templates by test class and fixture name; dropped after each class. */
  private static final Map<Class<?>, Map<String, SeededTemplate>> TEMPLATES =
      new ConcurrentHashMap<>();

  protected DriverManagerDataSource source;
  protected JdbcTemplate jdbc;
  protected TransactionTemplate tx;
  protected DeliveryStore deliveries;
  protected final RetryScheduler retryScheduler =
      new RetryScheduler(RetryPolicyProperties.defaults());
  protected String schema;
  protected UUID project;
  protected UUID endpoint;
  protected UUID event;
  protected UUID organizationId;

  /** Whether the running test is marked {@link UsesSeededFixture}; set before {@link #setUp()}. */
  private boolean onSeededFixture;

  /** The copy of a seeded fixture this test runs on, dropped after the test. */
  private IsolatedDatabase fixtureCopy;

  /** Extension callbacks run before every {@code @BeforeEach} method, so before setUp. */
  @RegisterExtension
  final BeforeEachCallback seededFixtureMarker =
      context ->
          onSeededFixture =
              AnnotationSupport.isAnnotated(context.getTestMethod(), UsesSeededFixture.class)
                  || AnnotationSupport.isAnnotated(context.getTestClass(), UsesSeededFixture.class);

  @BeforeEach
  protected void setUp() {
    if (onSeededFixture) {
      return;
    }
    schema = newSchemaName();
    connect(postgres.getJdbcUrl());
    // Schema is generated locally, never derived from external input.
    jdbc.execute("CREATE SCHEMA " + schema);
    migrate(MIGRATION_TARGET);
    tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    deliveries = new DeliveryStore(jdbc, tx, retryScheduler, new NoOpDeliveryMutationListener());
    seedIdentity();
  }

  @AfterEach
  void cleanUp() {
    if (onSeededFixture) {
      if (fixtureCopy != null) {
        SharedContainers.dropDatabase(fixtureCopy);
        // A reused instance (@TestInstance(PER_CLASS)) takes a fresh copy in its next test
        fixtureCopy = null;
      }
    } else if (jdbc != null) {
      jdbc.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
    }
  }

  @AfterAll
  static void dropSeededTemplates(TestInfo testInfo) {
    Map<String, SeededTemplate> templates = TEMPLATES.remove(testInfo.getTestClass().orElseThrow());
    if (templates != null) {
      templates.values().forEach(template -> SharedContainers.dropDatabase(template.database()));
    }
  }

  /**
   * Points this test at a private copy of the fixture {@code name} of this class and returns the
   * value its seeder returned. The first call for a name in this class runs {@code seeder} on a new
   * template database (see the class comment); later calls copy that template and ignore {@code
   * seeder}, so one name must always come with the same seeder.
   *
   * @param name the fixture's name, also the prefix of its database names (lowercase alphanumeric,
   *     1-16 characters, starting with a letter)
   * @param type the type of the seeder's value
   * @param seeder seeds the fixture through {@link #jdbc} and {@link #tx} after the identity rows
   *     ({@link #organizationId}, {@link #project}, {@link #event}) and returns what the tests need
   *     to know about it; it must not depend on the test that happens to run it
   */
  protected final <T> T useFixture(String name, Class<T> type, Supplier<T> seeder) {
    if (!onSeededFixture) {
      throw new IllegalStateException(
          "Mark the test or its class @UsesSeededFixture before calling useFixture");
    }
    if (fixtureCopy != null) {
      throw new IllegalStateException("A test runs on one seeded fixture only");
    }
    Map<String, SeededTemplate> templates =
        TEMPLATES.computeIfAbsent(getClass(), testClass -> new ConcurrentHashMap<>());
    SeededTemplate template = templates.get(name);
    if (template == null) {
      template = seedTemplate(name, seeder);
      templates.put(name, template);
    }
    fixtureCopy = SharedContainers.copyDatabase(name, template.database());
    schema = template.schema();
    organizationId = template.organizationId();
    project = template.project();
    endpoint = template.endpoint();
    event = template.event();
    connect(fixtureCopy.jdbcUrl());
    tx = new TransactionTemplate(new DataSourceTransactionManager(source));
    deliveries = new DeliveryStore(jdbc, tx, retryScheduler, new NoOpDeliveryMutationListener());
    return type.cast(template.value());
  }

  /** As {@link #useFixture(String, Class, Supplier)} for a seeder that returns nothing. */
  protected final void useFixture(String name, Runnable seeder) {
    useFixture(
        name,
        Object.class,
        () -> {
          seeder.run();
          return name;
        });
  }

  /** Whether the running test is marked {@link UsesSeededFixture}. */
  protected final boolean onSeededFixture() {
    return onSeededFixture;
  }

  protected void seedOrganization(UUID org) {
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'test')", org);
  }

  protected void seedProject(UUID id, UUID org, String name) {
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        id,
        org,
        name);
  }

  protected void seedEvent(UUID id, UUID projectId) {
    jdbc.update(
        "INSERT INTO events(id,project_id,event_type,payload,request_fingerprint) VALUES (?,?,'test.created','{}',?)",
        id,
        projectId,
        "a".repeat(64));
  }

  protected void migrate(String target) {
    Flyway.configure()
        .dataSource(source)
        .schemas(schema)
        .defaultSchema(schema)
        .target(target)
        .load()
        .migrate();
  }

  private <T> SeededTemplate seedTemplate(String name, Supplier<T> seeder) {
    IsolatedDatabase database = SharedContainers.newDatabase(name);
    boolean seeded = false;
    try {
      schema = newSchemaName();
      connect(database.jdbcUrl());
      // Schema is generated locally, never derived from external input.
      jdbc.execute("CREATE SCHEMA " + schema);
      migrate(MIGRATION_TARGET);
      for (String table :
          jdbc.queryForList(
              "SELECT tablename FROM pg_tables WHERE schemaname = ? ORDER BY tablename",
              String.class,
              schema)) {
        // Table names come from the catalog of the schema just migrated, never from input.
        jdbc.execute("ALTER TABLE " + schema + "." + table + " SET (autovacuum_enabled = false)");
      }
      tx = new TransactionTemplate(new DataSourceTransactionManager(source));
      deliveries = new DeliveryStore(jdbc, tx, retryScheduler, new NoOpDeliveryMutationListener());
      seedIdentity();
      Object value = seeder.get();
      seeded = true;
      return new SeededTemplate(database, schema, organizationId, project, endpoint, event, value);
    } finally {
      if (!seeded) {
        SharedContainers.dropDatabase(database);
      }
    }
  }

  private void seedIdentity() {
    UUID org = UUID.randomUUID();
    organizationId = org;
    project = UUID.randomUUID();
    endpoint = UUID.randomUUID();
    event = UUID.randomUUID();
    seedOrganization(org);
    seedProject(project, org, project.toString());
    seedEvent(event, project);
  }

  private void connect(String jdbcUrl) {
    source =
        new DriverManagerDataSource(
            jdbcUrl + (jdbcUrl.contains("?") ? "&" : "?") + "currentSchema=" + schema,
            postgres.getUsername(),
            postgres.getPassword());
    jdbc = new JdbcTemplate(source);
  }

  private static String newSchemaName() {
    return "delivery_" + UUID.randomUUID().toString().replace("-", "");
  }

  /** A seeded template database, its schema, its identity rows and its seeder's value. */
  private record SeededTemplate(
      IsolatedDatabase database,
      String schema,
      UUID organizationId,
      UUID project,
      UUID endpoint,
      UUID event,
      Object value) {}
}
