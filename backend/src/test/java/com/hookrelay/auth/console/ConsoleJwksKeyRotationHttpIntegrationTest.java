package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Key rotation with the bounded unknown-{@code kid} wait (finding R9.1-D3): when the realm
 * publishes a new key while its JWKS endpoint is slow, the first token of the new key is refused
 * within the wait (the console 401) instead of holding its request thread, the refetch it started
 * carries on, and once the fetch completes a retry of the same token is accepted. The rotation
 * costs one fetch. The same rotation with a prompt JWKS validates on the first request: {@code
 * ConsoleKeycloakE2ETest#givenRealmKeyRotated_whenOldAndNewTokensUsed_thenBothAccepted} with real
 * Keycloak.
 *
 * <p>The JWKS read timeout is raised to 10 s so the held answer, released by the test, is never cut
 * off by it; every other console setting is the {@code application.yml} default.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleJwksKeyRotationHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final Duration REFUSED_WITHIN = Duration.ofSeconds(1);
  private static final String ME = "/v1/console/me";

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.console.oidc.jwks-read-timeout", () -> "10s");
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  private ConsoleHttp console;

  @BeforeEach
  void client() {
    console = new ConsoleHttp(port);
  }

  @AfterEach
  void closeClient() {
    OIDC.releaseJwks();
    console.close();
  }

  // ==================== KEY ROTATION WHILE THE JWKS IS SLOW ====================

  @Test
  void givenKeyRotatedWhileJwksSlow_whenNewKeyTokenRetriedAfterFetch_thenRefusedFirstThenAccepted()
      throws Exception {
    // Given: the current key is cached; the realm then publishes a second key while its JWKS
    // endpoint holds every answer
    String oldKey = OIDC.token().sign();
    OpenApiContract.expect(console.get(ME, oldKey), 200);
    int fetchesBefore = OIDC.jwksRequests();
    OIDC.publishRotatedKey();
    OIDC.holdJwks();
    String newKey = OIDC.token().signWithRotatedKey();

    // When: the first request with the new key, then the fetch it started completes
    long started = System.nanoTime();
    HttpResponse<String> first = console.get(ME, newKey);
    Duration firstLatency = Duration.ofNanos(System.nanoTime() - started);
    Poll.until(
        Duration.ofSeconds(5),
        "the refetch the new key started reaching the JWKS endpoint",
        () -> OIDC.jwksRequests() > fetchesBefore);
    OIDC.releaseJwks();
    List<Integer> retries = new ArrayList<>();
    Poll.until(
        Duration.ofSeconds(5),
        Duration.ofMillis(50),
        "a retry with the new key accepted",
        () -> {
          int status = meStatus(newKey);
          retries.add(status);
          return status == 200;
        });

    // Then: refused within the wait, as the console 401, while the endpoint was slow
    OpenApiContract.expect(first, 401);
    assertThat(firstLatency).isLessThan(REFUSED_WITHIN);
    // Then: accepted on a retry once the fetch completed; nothing but 401 before
    assertThat(retries.getLast()).isEqualTo(200);
    assertThat(retries.subList(0, retries.size() - 1))
        .allSatisfy(status -> assertThat(status).isEqualTo(401));
    // Then: the old key still validates, and the rotation cost one fetch
    OpenApiContract.expect(console.get(ME, oldKey), 200);
    assertThat(OIDC.jwksRequests() - fetchesBefore).isEqualTo(1);
  }

  // ==================== HELPERS ====================

  private int meStatus(String token) {
    try {
      return console.get(ME, token).statusCode();
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", interrupted);
    }
  }
}
