package com.hookrelay.auth.keycloak;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.console.ConsoleProperties.KeycloakAdmin;
import com.hookrelay.testsupport.keycloak.KeycloakAdminStub;
import com.hookrelay.testsupport.time.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * Unit tests for {@link KeycloakAdminClient} ({@code docs/AUTH_PLAN.md} step A.7, H.2 and J)
 * against {@link KeycloakAdminStub}, a {@code com.sun.net.httpserver} stand-in for Keycloak's token
 * endpoint and Admin REST API on a loopback port: the token cache and its one refresh after a
 * {@code 401}, the outcomes of {@code 404}, {@code 5xx}, timeouts and refused connections, the
 * outcome meter, the refusal inside a transaction, and logs without the secret or a token. Timeouts
 * are short here (the production client's are 2 s and 5 s); a held answer waits on a latch, never a
 * sleep.
 */
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class KeycloakAdminClientTest {

  private static final String SUBJECT = "0b9c6f1e-3a52-4b0e-9a57-6f3f1f2d8c41";
  private static final String EMAIL = "Dev.Example@Example.com";
  private static final Duration CONNECT_TIMEOUT = Duration.ofMillis(500);
  private static final Duration RESPONSE_TIMEOUT = Duration.ofMillis(300);

  private KeycloakAdminStub keycloak;
  private SimpleMeterRegistry registry;
  private MutableClock clock;
  private KeycloakAdminClient client;

  @BeforeEach
  void setUp() {
    keycloak = KeycloakAdminStub.start();
    registry = new SimpleMeterRegistry();
    clock = new MutableClock(Instant.parse("2026-12-06T10:00:00Z"));
    client = client(keycloak.baseUrl(), keycloak.clientSecret());
  }

  @AfterEach
  void tearDown() throws IOException {
    client.close();
    keycloak.close();
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  // ==================== TOKEN TESTS ====================

  @Test
  void givenTokenCached_whenDeleteUser_thenOneTokenRequestForTwoDeletes() {
    // Given
    keycloak.putUser(SUBJECT, EMAIL, true);
    keycloak.putUser("second-user", "second@example.com", true);

    // When
    boolean first = client.deleteUser(SUBJECT);
    boolean second = client.deleteUser("second-user");

    // Then: one client-credentials grant served both deletions
    assertThat(first).isTrue();
    assertThat(second).isTrue();
    assertThat(keycloak.tokenRequests()).isOne();
    assertThat(keycloak.hasUser(SUBJECT)).isFalse();
    assertThat(keycloak.hasUser("second-user")).isFalse();
  }

  @Test
  void givenTokenWithinItsRenewalMargin_whenSecondRequest_thenNewTokenRequested() {
    // Given: a token of 60 s, renewed 30 s before it expires
    keycloak.tokenLifetimeSeconds(60);
    keycloak.putUser(SUBJECT, EMAIL, true);
    client.getUser(SUBJECT);

    // When: 31 s later
    clock.advance(Duration.ofSeconds(31));
    client.getUser(SUBJECT);

    // Then
    assertThat(keycloak.tokenRequests()).isEqualTo(2);
  }

  @Test
  void givenAdminApi401_whenDeleteUser_thenTokenRefreshedOnceAndRetried() {
    // Given: a cached token that the admin API now refuses once
    keycloak.putUser(SUBJECT, EMAIL, true);
    keycloak.putUser("cached", "cached@example.com", true);
    client.getUser("cached");
    keycloak.rejectNextAdminRequests(1);

    // When
    boolean deleted = client.deleteUser(SUBJECT);

    // Then: a new token, the request repeated once, the user deleted
    assertThat(deleted).isTrue();
    assertThat(keycloak.tokenRequests()).isEqualTo(2);
    assertThat(keycloak.adminRequests("DELETE", SUBJECT)).isEqualTo(2);
    assertThat(keycloak.hasUser(SUBJECT)).isFalse();
    assertThat(count("success")).isEqualTo(2);
  }

  @Test
  void givenAdminApi401Twice_whenDeleteUser_thenUnavailableAfterOneRetry() {
    // Given
    keycloak.putUser(SUBJECT, EMAIL, true);
    keycloak.rejectNextAdminRequests(2);

    // When / Then
    assertThatThrownBy(() -> client.deleteUser(SUBJECT))
        .isInstanceOf(KeycloakAdminUnavailableException.class);
    assertThat(keycloak.adminRequests("DELETE", SUBJECT)).isEqualTo(2);
    assertThat(keycloak.hasUser(SUBJECT)).isTrue();
    assertThat(count("failure")).isOne();
  }

  @Test
  void givenWrongClientSecret_whenGetUser_thenUnavailableWithoutAdminRequest() throws IOException {
    // Given
    client.close();
    client = client(keycloak.baseUrl(), "not-the-secret");
    keycloak.putUser(SUBJECT, EMAIL, true);

    // When / Then
    assertThatThrownBy(() -> client.getUser(SUBJECT))
        .isInstanceOf(KeycloakAdminUnavailableException.class);
    assertThat(keycloak.adminRequests("GET", SUBJECT)).isZero();
  }

  // ==================== DELETE TESTS ====================

  @Test
  void givenAdminApi404_whenDeleteUser_thenTreatedAsDeleted() {
    // Given: Keycloak has no such user (deleted by an earlier attempt or another instance)

    // When
    boolean deletedNow = client.deleteUser(SUBJECT);

    // Then: no exception; counted as not_found
    assertThat(deletedNow).isFalse();
    assertThat(count("not_found")).isOne();
    assertThat(count("failure")).isZero();
  }

  @Test
  void givenTimeout_whenDeleteUser_thenKeycloakAdminUnavailableException() {
    // Given: the admin API answers later than the response timeout
    keycloak.putUser(SUBJECT, EMAIL, true);
    client.getUser(SUBJECT);
    CountDownLatch release = new CountDownLatch(1);
    keycloak.holdResponses(release);

    // When / Then
    try {
      assertThatThrownBy(() -> client.deleteUser(SUBJECT))
          .isInstanceOf(KeycloakAdminUnavailableException.class);
    } finally {
      release.countDown();
    }
    assertThat(count("failure")).isOne();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void givenKeycloakDown_whenCalled_thenUnavailable(boolean delete) {
    // Given: every request is answered 503
    keycloak.putUser(SUBJECT, EMAIL, true);
    keycloak.available(false);

    // When / Then
    assertThatThrownBy(
            () -> {
              if (delete) {
                client.deleteUser(SUBJECT);
              } else {
                client.getUser(SUBJECT);
              }
            })
        .isInstanceOf(KeycloakAdminUnavailableException.class);
    assertThat(count("failure")).isOne();
  }

  @Test
  void givenConnectionRefused_whenDeleteUser_thenUnavailable() throws IOException {
    // Given: a port nothing listens on
    int port;
    try (ServerSocket socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    client.close();
    client = client("http://127.0.0.1:" + port, keycloak.clientSecret());

    // When / Then
    assertThatThrownBy(() -> client.deleteUser(SUBJECT))
        .isInstanceOf(KeycloakAdminUnavailableException.class);
  }

  // ==================== LOOKUP TESTS ====================

  @Test
  void givenUserPresent_whenGetUser_thenEmailAndVerifiedReturned() {
    // Given
    keycloak.putUser(SUBJECT, EMAIL, true);

    // When
    Optional<KeycloakUser> user = client.getUser(SUBJECT);

    // Then: as Keycloak holds it, with the full name of the name claim
    assertThat(user).contains(new KeycloakUser(EMAIL, true, "Dev Example"));
    assertThat(count("success")).isOne();
  }

  @Test
  void givenUnverifiedUserWithoutEmail_whenGetUser_thenNotVerified() {
    // Given
    keycloak.putUser(SUBJECT, null, true);

    // When
    Optional<KeycloakUser> user = client.getUser(SUBJECT);

    // Then: no email cannot be verified
    assertThat(user).contains(new KeycloakUser(null, false, "Dev Example"));
  }

  @Test
  void givenAdminApi404_whenGetUser_thenEmpty() {
    // When
    Optional<KeycloakUser> user = client.getUser(SUBJECT);

    // Then
    assertThat(user).isEmpty();
    assertThat(count("not_found")).isOne();
  }

  @Test
  void givenTimeout_whenGetUser_thenKeycloakAdminUnavailableException() {
    // Given
    keycloak.putUser(SUBJECT, EMAIL, true);
    CountDownLatch release = new CountDownLatch(1);
    keycloak.holdResponses(release);

    // When / Then
    try {
      assertThatThrownBy(() -> client.getUser(SUBJECT))
          .isInstanceOf(KeycloakAdminUnavailableException.class);
    } finally {
      release.countDown();
    }
  }

  // ==================== GUARD TESTS ====================

  @Test
  void givenActiveTransaction_whenGetUser_thenRefusedWithoutRequest() {
    // Given: the calling thread runs a database transaction
    TransactionSynchronizationManager.setActualTransactionActive(true);

    // When / Then (AGENTS.md rule 9)
    assertThatThrownBy(() -> client.getUser(SUBJECT)).isInstanceOf(IllegalStateException.class);
    assertThat(keycloak.requests()).isEmpty();
  }

  @Test
  void givenNotConfigured_whenDeleteUser_thenUnavailableWithoutRequest() throws IOException {
    // Given: no base URL and no secret
    client.close();
    client = client(null, null);

    // When / Then
    assertThatThrownBy(() -> client.deleteUser(SUBJECT))
        .isInstanceOf(KeycloakAdminUnavailableException.class);
    assertThat(keycloak.requests()).isEmpty();
    assertThat(count("failure")).isOne();
  }

  // ==================== LOGGING TESTS ====================

  @Test
  void givenFailure_whenLogged_thenNoSecretOrTokenInLog(CapturedOutput output) {
    // Given: a token obtained, then the admin API failing with 503 and with 401 twice
    keycloak.putUser(SUBJECT, EMAIL, true);
    client.getUser(SUBJECT);
    keycloak.rejectNextAdminRequests(2);
    assertThatThrownBy(() -> client.deleteUser(SUBJECT))
        .isInstanceOf(KeycloakAdminUnavailableException.class);
    keycloak.available(false);

    // When
    assertThatThrownBy(() -> client.getUser(SUBJECT))
        .isInstanceOf(KeycloakAdminUnavailableException.class);

    // Then: the status codes are logged, never the secret, a token or the address
    assertThat(output.getAll()).contains("answered 401").contains("answered 503");
    assertThat(output.getAll()).doesNotContain(keycloak.clientSecret()).doesNotContain(EMAIL);
    assertThat(keycloak.issuedTokens()).isNotEmpty();
    for (String token : keycloak.issuedTokens()) {
      assertThat(output.getAll()).doesNotContain(token);
    }
  }

  // ==================== HELPERS ====================

  private KeycloakAdminClient client(String baseUrl, String secret) {
    return new KeycloakAdminClient(
        new KeycloakAdmin(baseUrl, null, null, secret),
        JsonMapper.builder().build(),
        registry,
        CONNECT_TIMEOUT,
        RESPONSE_TIMEOUT,
        clock);
  }

  private double count(String outcome) {
    var counter =
        registry
            .find("hookrelay.console.keycloak_admin_requests")
            .tag("outcome", outcome)
            .counter();
    return counter == null ? 0 : counter.count();
  }
}
