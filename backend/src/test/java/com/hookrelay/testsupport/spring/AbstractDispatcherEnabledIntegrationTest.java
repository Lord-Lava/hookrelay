package com.hookrelay.testsupport.spring;

import com.hookrelay.testsupport.tls.TlsReceiver;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Base class for tests that run the outbound delivery engine end to end: outbox publishing, fan-out
 * consumption and the delivery dispatcher are enabled with short intervals, and a {@link
 * TlsReceiver} listens on {@code 127.0.0.1} (ephemeral port) for the duration of the class.
 *
 * <p>First consumer: R1.1 ({@code DispatcherEnabledContextIntegrationTest}). On the R0.2 baseline a
 * dispatcher-enabled context cannot start (audit H-01: no {@code WebhookSigner} bean), so no test
 * extends this class yet.
 *
 * <p>Registering a receiver endpoint (ruling X-01): create it through {@code
 * EndpointService.createEndpoint} with {@link #receiverUrl(String)} (the canonical URL has no
 * port), then store {@link #receiverDeliveryUrl(String)} through the repository or SQL so the
 * transport connects to the receiver's ephemeral port. The test address policy admits that port
 * only while the receiver runs.
 */
public abstract class AbstractDispatcherEnabledIntegrationTest
    extends AbstractHookRelayIntegrationTest {

  protected static TlsReceiver receiver;

  @DynamicPropertySource
  static void dispatcherFlavour(DynamicPropertyRegistry registry) {
    registry.add("hookrelay.delivery.dispatcher.enabled", () -> "true");
    registry.add("hookrelay.delivery.dispatcher.polling-interval", () -> "100ms");
    registry.add("hookrelay.delivery.dispatcher.recovery-interval", () -> "1s");
    registry.add("hookrelay.fanout.enabled", () -> "true");
    registry.add("hookrelay.fanout.rollout-reviewed", () -> "true");
    registry.add("hookrelay.fanout.accept-events-from", () -> "2000-01-01T00:00:00Z");
    registry.add("hookrelay.outbox.enabled", () -> "true");
    registry.add("hookrelay.outbox.scheduling-enabled", () -> "true");
    registry.add("hookrelay.outbox.poll-interval", () -> "200");
  }

  @BeforeAll
  static void startReceiver() {
    receiver = TlsReceiver.start();
  }

  @AfterAll
  static void stopReceiver() {
    if (receiver != null) {
      receiver.close();
      receiver = null;
    }
  }

  /** Canonical registration URL {@code https://receiver.test<path>} (no port). */
  protected static String receiverUrl(String path) {
    return receiver.url(path);
  }

  /** Delivery URL {@code https://receiver.test:<port><path>} of the running receiver. */
  protected static String receiverDeliveryUrl(String path) {
    return receiver.deliveryUrl(path);
  }
}
