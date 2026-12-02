package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.HookRelayApplication;
import com.hookrelay.delivery.repository.FanoutStore;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.testsupport.Tags;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.spring.AbstractDispatcherEnabledIntegrationTest;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.spring.HookRelayTestConfiguration;
import com.hookrelay.testsupport.time.Poll;
import com.hookrelay.testsupport.tls.RecordedRequest;
import com.hookrelay.testsupport.tls.ScriptedResponse;
import com.hookrelay.testsupport.tls.TestCertificates;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * Executed proof of the dispatcher's graceful drain (audit L-25, criterion H7).
 *
 * <p>The test closes a context, so it builds its own dispatcher-enabled application with {@link
 * SpringApplicationBuilder} (database and virtual host of its own from {@link SharedContainers},
 * the R0.2 seams from {@link HookRelayTestConfiguration}, the base class's {@link #receiver}) and
 * checks PostgreSQL afterwards through an independent connection. The class context of the base is
 * not used.
 */
@Tag(Tags.E2E)
class DeliveryDispatcherLifecycleIntegrationTest extends AbstractDispatcherEnabledIntegrationTest {

  private static final Logger log =
      LoggerFactory.getLogger(DeliveryDispatcherLifecycleIntegrationTest.class);

  private static final String INSTANCE_ID = "lifecycle-node-1";
  private static final Duration SHUTDOWN_PHASE_TIMEOUT = Duration.ofSeconds(20);
  private static final Duration RECEIVER_LATENCY = Duration.ofSeconds(2);
  private static final int PER_PROJECT_LIMIT = 4;

  // ==================== GRACEFUL DRAIN TESTS ====================

  @Test
  void givenInFlightAttempts_whenContextCloses_thenNoNewClaimsAndInFlightFinishBeforeClose() {
    // Given: eight due deliveries to a receiver answering after 2 s; the project limit of four
    // keeps four of them queued while the other four are in flight
    IsolatedDatabase database = SharedContainers.newDatabase("r31drain");
    ConfigurableApplicationContext application = start(database);
    JdbcTemplate independent =
        new JdbcTemplate(
            new DriverManagerDataSource(
                database.jdbcUrl(), database.username(), database.password()));
    try {
      DispatcherScenario scenario =
          new DispatcherScenario(
              application.getBean(JdbcTemplate.class),
              application.getBean(EndpointService.class),
              application.getBean(FanoutStore.class),
              application.getBean(TransactionTemplate.class),
              receiver);
      UUID projectId = scenario.project("drain");
      List<UUID> endpoints =
          IntStream.rangeClosed(1, 8)
              .mapToObj(index ->
                  scenario.endpoint(
                      projectId,
                      "/drain/" + index,
                      ScriptedResponse.status(200).withHeaderDelay(RECEIVER_LATENCY)))
              .toList();
      scenario.fanOut(projectId, endpoints);
      Poll.until(
          Duration.ofSeconds(10),
          Duration.ofMillis(20),
          "four attempts in flight",
          () -> scenario.startedAttempts(projectId) == PER_PROJECT_LIMIT);

      // When: the context closes while four attempts are in flight
      long start = System.nanoTime();
      application.close();
      Duration closeTook = Duration.ofNanos(System.nanoTime() - start);
      log.info("context close took {} ms", closeTook.toMillis());

      // Then: the in-flight attempts finished inside the shutdown phase
      assertThat(closeTook).isLessThan(SHUTDOWN_PHASE_TIMEOUT);
      assertThat(
              independent.queryForObject(
                  "SELECT count(*) FROM deliveries WHERE project_id=? AND status='DELIVERED'",
                  Integer.class,
                  projectId))
          .isEqualTo(PER_PROJECT_LIMIT);
      assertThat(
              independent.queryForObject(
                  "SELECT count(*) FROM delivery_attempts WHERE project_id=? AND outcome='SUCCEEDED'",
                  Integer.class,
                  projectId))
          .isEqualTo(PER_PROJECT_LIMIT);
      // Then: nothing is left leased by this instance or half-started
      assertThat(
              independent.queryForObject(
                  "SELECT count(*) FROM deliveries WHERE status='IN_PROGRESS' AND lease_owner=?",
                  Integer.class,
                  INSTANCE_ID))
          .isZero();
      assertThat(
              independent.queryForObject(
                  "SELECT count(*) FROM delivery_attempts WHERE project_id=? AND outcome='STARTED'",
                  Integer.class,
                  projectId))
          .isZero();
      // Then: no claim after stop, although capacity freed up during the drain
      assertThat(
              independent.queryForObject(
                  """
                  SELECT count(*) FROM deliveries
                  WHERE project_id=? AND status='PENDING' AND attempt_count=0
                  """,
                  Integer.class,
                  projectId))
          .isEqualTo(endpoints.size() - PER_PROJECT_LIMIT);
      List<RecordedRequest> drainRequests =
          receiver.requests().stream()
              .filter(request -> request.requestTarget().startsWith("/drain/"))
              .toList();
      assertThat(drainRequests).hasSize(PER_PROJECT_LIMIT);
    } finally {
      application.close();
      scenarioCleanup();
    }
  }

  // ==================== HELPERS ====================

  private static void scenarioCleanup() {
    for (int index = 1; index <= 8; index++) {
      receiver.script("/drain/" + index).reset();
    }
  }

  /** A dispatcher-enabled application on its own database and virtual host. */
  private static ConfigurableApplicationContext start(IsolatedDatabase database) {
    String virtualHost = SharedContainers.newVhost("r31drain");
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    String bundle =
        "--spring.ssl.bundle.jks." + AbstractHookRelayIntegrationTest.WEBHOOK_TEST_SSL_BUNDLE;
    String[] arguments = {
      "--spring.profiles.active=test",
      "--spring.datasource.url=" + database.jdbcUrl(),
      "--spring.datasource.username=" + database.username(),
      "--spring.datasource.password=" + database.password(),
      "--spring.rabbitmq.host=" + broker.getHost(),
      "--spring.rabbitmq.port=" + broker.getAmqpPort(),
      "--spring.rabbitmq.username=" + broker.getAdminUsername(),
      "--spring.rabbitmq.password=" + broker.getAdminPassword(),
      "--spring.rabbitmq.virtual-host=" + virtualHost,
      bundle + ".truststore.location=" + TestCertificates.truststorePath().toUri(),
      bundle + ".truststore.password=" + TestCertificates.truststorePassword(),
      bundle + ".truststore.type=PKCS12",
      "--hookrelay.delivery.transport.ssl-bundle="
          + AbstractHookRelayIntegrationTest.WEBHOOK_TEST_SSL_BUNDLE,
      "--hookrelay.outbox.enabled=false",
      "--hookrelay.fanout.enabled=false",
      "--hookrelay.delivery.dispatcher.enabled=true",
      "--hookrelay.delivery.dispatcher.instance-id=" + INSTANCE_ID,
      "--hookrelay.delivery.dispatcher.polling-interval=100ms",
      "--hookrelay.delivery.dispatcher.recovery-interval=1s"
    };
    return new SpringApplicationBuilder(
            HookRelayApplication.class, HookRelayTestConfiguration.class)
        .web(WebApplicationType.NONE)
        .run(arguments);
  }
}
