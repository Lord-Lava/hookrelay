package com.hookrelay.testsupport.spring;

import com.hookrelay.contract.ContractEvidenceExtension;
import com.hookrelay.testsupport.containers.IsolatedDatabase;
import com.hookrelay.testsupport.containers.SharedContainers;
import com.hookrelay.testsupport.tls.TestCertificates;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.rabbitmq.RabbitMQContainer;

/**
 * Base class for Spring integration tests: the full application context on shared, isolated
 * infrastructure.
 *
 * <ul>
 *   <li>One PostgreSQL server and one RabbitMQ broker per JVM ({@link SharedContainers}); every
 *       context gets its own database and virtual host, created when the context is built.
 *   <li>{@code @ActiveProfiles("test")} loads {@code src/test/resources/application-test.yml}
 *       (static defaults: synthetic signing key, outbox/fan-out/dispatcher off, small pool).
 *   <li>{@link HookRelayTestConfiguration} replaces the DNS resolver and the SSRF address policy
 *       with the loopback-receiver seams; the transport trusts the generated test certificates
 *       through the {@value #WEBHOOK_TEST_SSL_BUNDLE} SSL bundle.
 *   <li>{@code @DirtiesContext(AFTER_CLASS)} closes each class's context (pools, schedulers,
 *       listener containers), so "database per context" is exact and the shared server stays within
 *       its connection budget.
 *   <li>{@link ContractEvidenceExtension} names the running test for the OpenAPI contract evidence
 *       and checks, after the class, that each status the proof map credits it with was asserted.
 * </ul>
 *
 * <p>Subclasses add their own {@code @DynamicPropertySource} for deviations and may override the
 * web environment with their own {@code @SpringBootTest}. A key must be registered at one level
 * only: spring-test invokes a subclass's {@code @DynamicPropertySource} methods before its
 * superclasses', so a superclass registration of the same key wins.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@Import(HookRelayTestConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ExtendWith(ContractEvidenceExtension.class)
public abstract class AbstractHookRelayIntegrationTest {

  public static final String WEBHOOK_TEST_SSL_BUNDLE = "webhook-test";

  /**
   * Registers the infrastructure of the context being built. The database and virtual host are
   * created eagerly here, once per context: suppliers registered with {@link
   * DynamicPropertyRegistry} are re-evaluated on every property read and must stay side-effect
   * free.
   */
  @DynamicPropertySource
  static void sharedInfrastructure(DynamicPropertyRegistry registry) {
    IsolatedDatabase database = SharedContainers.newDatabase("ctx");
    String virtualHost = SharedContainers.newVhost("ctx");
    RabbitMQContainer broker = SharedContainers.rabbitmq();
    String brokerHost = broker.getHost();
    int brokerPort = broker.getAmqpPort();
    String brokerUsername = broker.getAdminUsername();
    String brokerPassword = broker.getAdminPassword();
    String truststoreLocation = TestCertificates.truststorePath().toUri().toString();
    String truststorePassword = TestCertificates.truststorePassword();

    registry.add("spring.datasource.url", database::jdbcUrl);
    registry.add("spring.datasource.username", database::username);
    registry.add("spring.datasource.password", database::password);
    registry.add("spring.rabbitmq.host", () -> brokerHost);
    registry.add("spring.rabbitmq.port", () -> brokerPort);
    registry.add("spring.rabbitmq.username", () -> brokerUsername);
    registry.add("spring.rabbitmq.password", () -> brokerPassword);
    registry.add("spring.rabbitmq.virtual-host", () -> virtualHost);
    String bundle = "spring.ssl.bundle.jks." + WEBHOOK_TEST_SSL_BUNDLE + ".truststore.";
    registry.add(bundle + "location", () -> truststoreLocation);
    registry.add(bundle + "password", () -> truststorePassword);
    registry.add(bundle + "type", () -> "PKCS12");
    registry.add("hookrelay.delivery.transport.ssl-bundle", () -> WEBHOOK_TEST_SSL_BUNDLE);
  }
}
