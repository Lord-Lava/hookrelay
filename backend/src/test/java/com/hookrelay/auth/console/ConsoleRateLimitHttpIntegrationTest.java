package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.console.ConsoleAction;
import com.hookrelay.console.ConsoleProperties;
import com.hookrelay.console.ConsoleRateLimitProperties.ActionQuota;
import com.hookrelay.testsupport.ContractRequests;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * The console's per-user request window over real HTTP and PostgreSQL ({@code docs/AUTH_PLAN.md}
 * step A.8, J): the application on a random port with the console enabled against {@link
 * TestOidcProvider} and a request limit of three per hour, so no window ends during a test; the
 * window-elapsed case shortens the user's stored window to one second and polls. A request beyond
 * the window is 429 {@code console-rate-limited} with {@code Retry-After}, on every console
 * operation and before its permission check; one user's requests never use another's window;
 * exactly the limit is admitted under concurrency; a database failure of the limiter is a 503,
 * never an admission. The per-action quotas are {@code ConsoleActionQuotaHttpIntegrationTest}'s,
 * whose context keeps the default request window.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ConsoleRateLimitHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final int LIMIT = 3;
  private static final int WINDOW_SECONDS = 3600;
  private static final String ME = "/v1/console/me";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.console.rate-limit.requests", () -> LIMIT);
    registry.add("hookrelay.console.rate-limit.window-seconds", () -> WINDOW_SECONDS);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private MeterRegistry registry;
  @Autowired private ConsoleProperties properties;
  @Autowired private ConsoleActionLimiter actionLimiter;

  private ConsoleFixtures fixtures;
  private ConsoleHttp http;

  @BeforeEach
  void open() {
    fixtures = new ConsoleFixtures(jdbc, OIDC);
    http = new ConsoleHttp(port);
  }

  @AfterEach
  void cleanUp() {
    http.close();
    OIDC.userInfoFailing(false);
    jdbc.execute("DROP TRIGGER IF EXISTS a8_limiter_fault ON console_request_limits");
    jdbc.execute("DROP FUNCTION IF EXISTS a8_limiter_fault()");
    fixtures.truncate();
  }

  // ==================== REQUEST WINDOW ====================

  @Test
  void givenRequestLimitThree_whenFourthRequestInWindow_then429ConsoleRateLimitedWithRetryAfter()
      throws Exception {
    // Given: a user's three console requests in the window
    ConsoleUser user = fixtures.user("limited");
    String token = fixtures.token(user);
    for (int request = 0; request < LIMIT; request++) {
      OpenApiContract.expect(http.get(ME, token), 200);
    }
    double rateLimitedBefore = rateLimited();

    // When: a fourth request in the same window
    HttpResponse<String> limited = http.get(ME, token);

    // Then: the documented typed 429 with Retry-After within the window, never stored
    OpenApiContract.expect(limited, 429);
    OpenApiContract.expectExample(limited, "ConsoleRateLimited");
    assertThat(Integer.parseInt(limited.headers().firstValue("Retry-After").orElseThrow()))
        .isBetween(1, WINDOW_SECONDS);
    assertThat(limited.headers().allValues("Cache-Control")).containsExactly("no-store");
    // Then: the refused request was not counted, and the decision was
    assertThat(requests(user)).isEqualTo(LIMIT);
    assertThat(rateLimited()).isEqualTo(rateLimitedBefore + 1);
  }

  @Test
  void givenEqualIatClaimConflict_whenWindowUsed_then429BeforeTheLiveClaimLookup()
      throws Exception {
    // Given: claims A stored at iat t, an identity provider that cannot answer, and a token with
    // claims B at the same iat, which asks it for the live claims on every request
    String subject = UUID.randomUUID().toString();
    Instant t = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60);
    OpenApiContract.expect(http.get(ME, claims(subject, t, "a@example.com")), 200);
    OIDC.userInfoFailing(true);
    String conflicting = claims(subject, t, "b@example.com");
    int lookupsBefore = OIDC.userInfoRequests();

    // When: the window's two remaining requests, then one more
    for (int request = 1; request < LIMIT; request++) {
      OpenApiContract.expect(http.get(ME, conflicting), 200);
    }
    HttpResponse<String> limited = http.get(ME, conflicting);

    // Then: the request window is charged before the lookup, so the refused request asks nothing
    OpenApiContract.expect(limited, 429);
    assertThat(OIDC.userInfoRequests() - lookupsBefore).isEqualTo(LIMIT - 1);
  }

  @Test
  void givenTwoUsers_whenOneExhaustsLimit_thenOtherUnaffected() throws Exception {
    // Given: one user used its window
    ConsoleUser exhausted = fixtures.user("exhausted");
    ConsoleUser other = fixtures.user("other");
    String exhaustedToken = fixtures.token(exhausted);
    for (int request = 0; request < LIMIT; request++) {
      OpenApiContract.expect(http.get(ME, exhaustedToken), 200);
    }
    OpenApiContract.expect(http.get(ME, exhaustedToken), 429);

    // When: the other user's requests
    String otherToken = fixtures.token(other);
    for (int request = 0; request < LIMIT; request++) {
      // Then: each is admitted; the windows are per authenticated user
      OpenApiContract.expect(http.get(ME, otherToken), 200);
    }
    assertThat(requests(other)).isEqualTo(LIMIT);
    assertThat(requests(exhausted)).isEqualTo(LIMIT);
  }

  @Test
  void givenWindowElapsed_whenRequested_thenAllowedAgain() throws Exception {
    // Given: an exhausted window that the database clock ends one second from now (the database
    // clock decides, so MutableClock cannot move it)
    ConsoleUser user = fixtures.user("elapsed");
    String token = fixtures.token(user);
    for (int request = 0; request < LIMIT; request++) {
      OpenApiContract.expect(http.get(ME, token), 200);
    }
    jdbc.update(
        "UPDATE console_request_limits SET window_end = clock_timestamp() + interval '1 second'"
            + " WHERE user_id = ?",
        user.id());
    OpenApiContract.expect(http.get(ME, token), 429);

    // When: the user keeps asking until the window ended
    Poll.until(
        Duration.ofSeconds(10),
        Duration.ofMillis(200),
        "a console request admitted after the window ended",
        () -> statusOf(ME, token) == 200);

    // Then: a new window counts from one, ending a full window after the admitted request
    assertThat(requests(user)).isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT window_end > clock_timestamp() + interval '3500 seconds'"
                    + " FROM console_request_limits WHERE user_id = ?",
                Boolean.class,
                user.id()))
        .isTrue();
  }

  @Test
  void givenConcurrentRequestsAtLimit_whenSent_thenExactlyLimitAdmitted() throws Exception {
    // Given: a provisioned user with a fresh window and 32 requests released together
    ConsoleUser user = fixtures.user("racer");
    String token = fixtures.token(user);

    // When
    List<Integer> statuses = Races.race(32, () -> statusOf(ME, token));

    // Then: the database decides once per request: exactly the limit is admitted, the rest is 429
    assertThat(statuses).filteredOn(status -> status == 200).hasSize(LIMIT);
    assertThat(statuses).filteredOn(status -> status == 429).hasSize(32 - LIMIT);
    assertThat(requests(user)).isEqualTo(LIMIT);
  }

  // ==================== EVERY CONSOLE OPERATION ====================

  @Test
  void givenEveryConsoleOperation_whenQuotaExhausted_then429Documented() throws Exception {
    // Given: a user whose window is used (a verified member of nothing: every route that got past
    // the limiter would answer 404 or 403 for the random IDs below)
    ConsoleUser user = fixtures.user("everyroute");
    String token = fixtures.token(user);
    for (int request = 0; request < LIMIT; request++) {
      OpenApiContract.expect(http.get(ME, token), 200);
    }
    Map<String, Integer> before = fixtures.rowCounts();
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER);
    URI base = URI.create("http://127.0.0.1:" + port + "/");

    // When / Then: the limiter answers before the permission check, on every console operation
    try (HttpClient client = HttpClient.newHttpClient()) {
      for (Operation operation : operations) {
        HttpResponse<String> response =
            client.send(
                ContractRequests.request(base, operation, UUID.randomUUID(), null)
                    .header("Authorization", "Bearer " + token)
                    .build(),
                HttpResponse.BodyHandlers.ofString());
        OpenApiContract.expect(response, 429);
        OpenApiContract.expectExample(response, "ConsoleRateLimited");
        assertThat(response.headers().firstValue("Retry-After")).as("%s", operation).isPresent();
        assertThat(response.headers().allValues("Cache-Control"))
            .as("%s", operation)
            .containsExactly("no-store");
      }
    }
    // Then: nothing changed and the window still holds the three admitted requests
    assertThat(operations).hasSize(40);
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(requests(user)).isEqualTo(LIMIT);
  }

  // ==================== FAILURES ====================

  @Test
  void givenLimiterDatabaseFailure_whenRequested_then503AndNeverAdmitted() throws Exception {
    // Given: the limiter's statement fails with a transient database error (serialization_failure
    // raised by a trigger on its table) after the user was resolved
    ConsoleUser user = fixtures.user("fault");
    jdbc.execute(
        """
        CREATE FUNCTION a8_limiter_fault() RETURNS trigger LANGUAGE plpgsql AS $$
        BEGIN
          RAISE EXCEPTION 'synthetic limiter fault' USING ERRCODE = '40001';
        END $$
        """);
    jdbc.execute(
        "CREATE TRIGGER a8_limiter_fault BEFORE INSERT ON console_request_limits"
            + " FOR EACH ROW EXECUTE FUNCTION a8_limiter_fault()");

    // When
    HttpResponse<String> response = http.get(ME, fixtures.token(user));

    // Then: the database 503 with Retry-After, never the profile: the request was not admitted
    OpenApiContract.expect(response, 503);
    OpenApiContract.expectExample(response, "ServiceUnavailable");
    assertThat(response.headers().firstValue("Retry-After")).hasValue("2");
    assertThat(response.body()).doesNotContain(user.email()).doesNotContain("synthetic");
  }

  // ==================== CHECKOUT-START (DEFINED FOR PHASE B) ====================

  @Test
  void givenCheckoutStartAction_whenBound_thenDefaultTenPerHour() {
    // Given: the bound defaults, and an organization's checkout attempts outside any transaction
    // (checkout-start is charged on attempt, step B.5)
    ActionQuota quota = properties.rateLimit().quota(ConsoleAction.CHECKOUT_START);
    UUID organization = UUID.randomUUID();

    // When: ten attempts are charged
    for (int attempt = 0; attempt < 10; attempt++) {
      actionLimiter.acquire(ConsoleAction.CHECKOUT_START, organization);
    }

    // Then: ten per hour, the eleventh refused with the hour's Retry-After
    assertThat(quota).isEqualTo(new ActionQuota(10, Duration.ofHours(1)));
    assertThat(ConsoleAction.CHECKOUT_START.chargedOnAttempt()).isTrue();
    assertThatThrownBy(() -> actionLimiter.acquire(ConsoleAction.CHECKOUT_START, organization))
        .isInstanceOfSatisfying(
            ConsoleRateLimitedException.class,
            limited -> assertThat(limited.retryAfterSeconds()).isBetween(3500, 3600));
    assertThat(
            jdbc.queryForObject(
                "SELECT count FROM console_action_limits"
                    + " WHERE action = 'checkout-start' AND subject_id = ?",
                Integer.class,
                organization))
        .isEqualTo(10);
  }

  // ==================== HELPERS ====================

  private int statusOf(String path, String token) {
    try {
      return http.get(path, token).statusCode();
    } catch (Exception failure) {
      throw new IllegalStateException("request failed", failure);
    }
  }

  private int requests(ConsoleUser user) {
    return jdbc.queryForObject(
        "SELECT requests FROM console_request_limits WHERE user_id = ?", Integer.class, user.id());
  }

  private static String claims(String subject, Instant issuedAt, String email) {
    return OIDC.token()
        .subject(subject)
        .issuedAt(issuedAt)
        .email(email)
        .emailVerified(true)
        .name("Conflict")
        .sign();
  }

  private double rateLimited() {
    return registry
        .get("hookrelay.console.requests")
        .tag("outcome", "rate_limited")
        .counter()
        .count();
  }
}
