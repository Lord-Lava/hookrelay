package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The JWKS outage tolerance over real HTTP (step A.2 of {@code docs/AUTH_PLAN.md}, H.2): with a
 * 2-second cache, a 1-second refetch interval and the binding's shortest outage tolerance (1
 * minute), the last good key set keeps validating tokens after the cache expired while the identity
 * provider is unreachable, and stops (401, never 5xx) once the tolerance has passed since the last
 * successful fetch. The production minimums of rule CFG-14 do not apply outside the {@code prod}
 * profile. Waiting uses bounded polling ({@link Poll}), not sleeps.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleJwksOutageHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final Duration CACHE_TTL = Duration.ofSeconds(2);
  private static final Duration OUTAGE_TOLERANCE = Duration.ofMinutes(1);

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.console.oidc.jwks-cache-ttl", () -> "2s");
    registry.add("hookrelay.console.oidc.jwks-min-refetch-interval", () -> "1s");
    registry.add("hookrelay.console.oidc.jwks-outage-tolerance", () -> "1m");
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry meters;
  private HttpClient client;
  private URI base;

  @BeforeEach
  void openClient() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    base = URI.create("http://127.0.0.1:" + port + "/");
  }

  @AfterEach
  void cleanUp() {
    client.close();
    OIDC.reachable();
    jdbc.execute("TRUNCATE users CASCADE");
  }

  @Test
  void givenJwksUnreachableWithinOutageTolerance_whenCachedKidUsedAfterCacheTtl_then200()
      throws Exception {
    // Given: a fresh successful fetch, then Keycloak becomes unreachable
    Instant fetched = freshFetch();
    OIDC.unreachable();
    double failuresBefore = jwksFetchFailures();
    awaitPast(fetched.plus(CACHE_TTL).plusMillis(500));

    // When: a token of the cached key after the cache expired, inside the outage tolerance
    HttpResponse<String> response = me();

    // Then: the refetch failed and the last good key set still validated the token
    OpenApiContract.expect(response, 200);
    assertThat(jwksFetchFailures()).isGreaterThan(failuresBefore);
  }

  @Test
  void givenJwksUnreachableBeyondOutageTolerance_whenGetMe_then401NotServerError()
      throws Exception {
    // Given: a fresh successful fetch, then Keycloak becomes unreachable
    Instant fetched = freshFetch();
    OIDC.unreachable();
    List<Integer> statuses = new ArrayList<>();
    List<Instant> times = new ArrayList<>();

    // When: a valid token once a second, until the console refuses it
    Poll.until(
        OUTAGE_TOLERANCE.plusSeconds(30),
        Duration.ofSeconds(1),
        "a console 401 once the outage tolerance has passed",
        () -> {
          HttpResponse<String> response = meOrFail();
          statuses.add(response.statusCode());
          times.add(Instant.now());
          return response.statusCode() == 401;
        });

    // Then: 200 while the tolerance lasted, then 401 (fails closed), never a server error
    int rejected = statuses.indexOf(401);
    assertThat(statuses.subList(0, rejected)).isNotEmpty().containsOnly(200);
    assertThat(times.get(rejected))
        .isAfterOrEqualTo(fetched.plus(OUTAGE_TOLERANCE).minusSeconds(2));
    assertThat(statuses).doesNotContain(500, 502, 503);
  }

  // ==================== HELPERS ====================

  /** Lets the cache expire, then makes one request that fetches the key set; returns its time. */
  private Instant freshFetch() throws Exception {
    OpenApiContract.expect(me(), 200);
    Instant last = OIDC.jwksRequestTimes().getLast();
    awaitPast(last.plus(CACHE_TTL).plusMillis(500));
    int before = OIDC.jwksRequests();
    OpenApiContract.expect(me(), 200);
    assertThat(OIDC.jwksRequests()).isGreaterThan(before);
    return OIDC.jwksRequestTimes().getLast();
  }

  private static void awaitPast(Instant instant) {
    Poll.until(
        Duration.between(Instant.now(), instant).plusSeconds(5),
        Duration.ofMillis(100),
        "clock past " + instant,
        () -> Instant.now().isAfter(instant));
  }

  private HttpResponse<String> me() throws IOException, InterruptedException {
    return client.send(
        HttpRequest.newBuilder(base.resolve("/v1/console/me"))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + OIDC.token().sign())
            .GET()
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private HttpResponse<String> meOrFail() {
    try {
      return me();
    } catch (IOException failure) {
      throw new UncheckedIOException(failure);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted", interrupted);
    }
  }

  private double jwksFetchFailures() {
    return meters.get("hookrelay.console.jwks_fetch_failures").counter().count();
  }
}
