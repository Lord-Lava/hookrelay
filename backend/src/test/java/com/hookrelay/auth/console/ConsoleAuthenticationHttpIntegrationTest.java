package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyAuthService;
import com.hookrelay.testsupport.ContractRequests;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.OpenApiContract.Operation;
import com.hookrelay.testsupport.OpenApiContract.SecurityScheme;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.http.RawHttpClient;
import com.hookrelay.testsupport.http.RawHttpResponse;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.oidc.TestOidcProvider.TokenBuilder;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Console authentication over real HTTP (step A.2 of {@code docs/AUTH_PLAN.md}, J; ADR-029): the
 * application on a random port with the console enabled against {@link TestOidcProvider}, real
 * PostgreSQL, and the default JWKS settings (5-minute cache, two fetches per 30 s, 1-hour outage
 * tolerance; {@code ConsoleJwksOutageHttpIntegrationTest} covers short ones). Every console 401 is
 * the {@code ConsoleUnauthorized} problem, never a 500.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(ConsoleTestRoutes.class)
@ExtendWith(OutputCaptureExtension.class)
class ConsoleAuthenticationHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final int QUOTA = 8;
  private static final String ME = "/v1/console/me";
  private static final String VERIFIED_ONLY = "/v1/console/test/verified";
  private static final String NO_CONTENT = "/v1/console/test/no-content";
  private static final String CHALLENGE = "Bearer realm=\"hookrelay-console\"";
  private static final String INVALID_TOKEN = CHALLENGE + ", error=\"invalid_token\"";
  private static final String PATH_REJECTED = "Request path is not acceptable";
  private static final List<String> SPRING_SECURITY_HEADERS =
      List.of(
          "X-Frame-Options",
          "X-Content-Type-Options",
          "X-XSS-Protection",
          "Pragma",
          "Expires",
          "Strict-Transport-Security");

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.rate-limit.requests", () -> QUOTA);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private MeterRegistry meters;
  @Autowired private ApplicationContext context;
  private HttpClient client;
  private RawHttpClient rawClient;
  private URI base;

  @BeforeEach
  void openClients() {
    client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    rawClient = new RawHttpClient("127.0.0.1", port);
    base = URI.create("http://127.0.0.1:" + port + "/");
  }

  @AfterEach
  void cleanUp() {
    client.close();
    OIDC.reachable();
    OIDC.userInfoFailing(false);
    jdbc.execute("TRUNCATE users CASCADE");
    jdbc.execute("TRUNCATE organizations CASCADE");
  }

  // ==================== PROVISIONING AND GET /v1/console/me ====================

  @Test
  void givenValidToken_whenGetMe_thenUserProvisionedAnd200NoStore() throws Exception {
    // Given: a Keycloak-shaped access token of a subject HookRelay has never seen
    TokenBuilder token = OIDC.token().email(" Dev.Example@Example.COM ").name("Dev Example");

    // When
    HttpResponse<String> response = get(ME, token.sign());

    // Then: 200 with the provisioned profile, never stored by a cache
    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    OpenApiContract.expect(response, 200);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    JsonNode body = mapper.readTree(response.body());
    assertThat(body.path("email").asString()).isEqualTo("Dev.Example@Example.COM");
    assertThat(body.path("emailVerified").asBoolean()).isTrue();
    assertThat(body.path("displayName").asString()).isEqualTo("Dev Example");
    Map<String, Object> row = userRow(token.subject());
    assertThat(row.get("id").toString()).isEqualTo(body.path("id").asString());
    assertThat(row.get("identity_provider")).isEqualTo("keycloak");
    assertThat(row.get("email_normalized")).isEqualTo("dev.example@example.com");
    assertThat(row.get("status")).isEqualTo("ACTIVE");
    assertThat(row.get("email_claims_iat")).isEqualTo(Timestamp.from(token.issuedAt()));
    assertThat(row.get("email_claims_conflicted")).isEqualTo(false);
    assertThat(row.get("last_seen_at")).isNotNull();
  }

  @Test
  void givenUnverifiedEmail_whenGetMe_then200WithEmailVerifiedFalse() throws Exception {
    // Given
    TokenBuilder token = OIDC.token().emailVerified(false);

    // When
    HttpResponse<String> response = get(ME, token.sign());

    // Then: GET /v1/console/me is the one route an unverified user may call (H.5)
    OpenApiContract.expect(response, 200);
    assertThat(mapper.readTree(response.body()).path("emailVerified").asBoolean()).isFalse();
    assertThat(userRow(token.subject()).get("email_verified")).isEqualTo(false);
  }

  @Test
  void givenDeletionPendingUser_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given: a provisioned user whose account deletion has started
    TokenBuilder token = OIDC.token();
    OpenApiContract.expect(get(ME, token.sign()), 200);
    jdbc.update(
        "UPDATE users SET status = 'DELETION_PENDING', deletion_requested_at = now()"
            + " WHERE subject = ?",
        token.subject());

    // When: a still-valid token of that user
    HttpResponse<String> response = get(ME, token.sign());

    // Then
    assertConsoleUnauthorized(response, INVALID_TOKEN);
    assertThat(userRow(token.subject()).get("status")).isEqualTo("DELETION_PENDING");
  }

  @Test
  void givenSameSubjectTwiceWithinSixtySeconds_whenGetMe_thenNoSecondWrite() throws Exception {
    // Given: the subject's first request provisioned its row
    TokenBuilder token = OIDC.token();
    String signed = token.sign();
    OpenApiContract.expect(get(ME, signed), 200);
    Map<String, Object> first = userRow(token.subject());

    // When: the same token again, inside the 60-second window
    HttpResponse<String> response = get(ME, signed);

    // Then: answered from the stored row without a write (same row version and last_seen_at)
    OpenApiContract.expect(response, 200);
    Map<String, Object> second = userRow(token.subject());
    assertThat(second.get("row_version")).isEqualTo(first.get("row_version"));
    assertThat(second.get("last_seen_at")).isEqualTo(first.get("last_seen_at"));
  }

  @Test
  void
      givenStaleTokenIssuedBeforeNewerClaims_whenProvisioned_thenStoredEmailAndVerifiedFlagNotRegressed()
          throws Exception {
    // Given: a verified email at t0, then a token issued at t1 > t0 with a new, unverified email
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    String subject = UUID.randomUUID().toString();
    String oldToken =
        OIDC.token()
            .subject(subject)
            .issuedAt(now.minusSeconds(120))
            .email("old@example.com")
            .emailVerified(true)
            .sign();
    String newToken =
        OIDC.token()
            .subject(subject)
            .issuedAt(now.minusSeconds(60))
            .email("new@example.com")
            .emailVerified(false)
            .sign();
    assertThat(get(ME, oldToken).statusCode()).isEqualTo(200);
    assertThat(get(ME, newToken).statusCode()).isEqualTo(200);
    jdbc.update(
        "UPDATE users SET last_seen_at = now() - interval '5 minutes' WHERE subject = ?", subject);

    // When: the older token, with the earlier email and email_verified true, is replayed
    HttpResponse<String> replay = get(ME, oldToken);
    HttpResponse<String> verifiedOnly = get(VERIFIED_ONLY, oldToken);

    // Then: the stored claims and their watermark are the newer token's; only last_seen_at moved
    assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
    JsonNode body = mapper.readTree(replay.body());
    assertThat(body.path("email").asString()).isEqualTo("new@example.com");
    assertThat(body.path("emailVerified").asBoolean()).isFalse();
    Map<String, Object> row = userRow(subject);
    assertThat(row.get("email")).isEqualTo("new@example.com");
    assertThat(row.get("email_verified")).isEqualTo(false);
    assertThat(row.get("email_claims_iat")).isEqualTo(Timestamp.from(now.minusSeconds(60)));
    assertThat(row.get("recently_seen")).isEqualTo(true);
    // Then: the verified-email rule uses the stored flag, not the replayed token's claim
    assertEmailNotVerified(verifiedOnly);
  }

  @Test
  void
      givenAtoBtoATokenSequence_whenDelayedBTokenReplayedAfterMatchingNewerAToken_thenWatermarkAdvancedAndClaimsNotRegressed()
          throws Exception {
    // Given: claims A stored at t0
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    String subject = UUID.randomUUID().toString();
    assertThat(get(ME, claimsA(subject, now.minusSeconds(90))).statusCode()).isEqualTo(200);

    // When: a newer token with the same claims A (t2) arrives within 60 seconds, then a delayed
    // token issued in between (t0 < t1 < t2) that carries claims B
    HttpResponse<String> newerA = get(ME, claimsA(subject, now.minusSeconds(30)));
    String delayedB =
        OIDC.token()
            .subject(subject)
            .issuedAt(now.minusSeconds(60))
            .email("b@example.com")
            .emailVerified(true)
            .name("B")
            .sign();
    HttpResponse<String> replayB = get(ME, delayedB);

    // Then: the matching newer token advanced the watermark to t2, so B (t1) changes nothing
    assertThat(newerA.statusCode()).isEqualTo(200);
    assertThat(replayB.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(replayB.body()).path("email").asString()).isEqualTo("a@example.com");
    Map<String, Object> row = userRow(subject);
    assertThat(row.get("email")).isEqualTo("a@example.com");
    assertThat(row.get("display_name")).isEqualTo("A");
    assertThat(row.get("email_claims_iat")).isEqualTo(Timestamp.from(now.minusSeconds(30)));
  }

  @Test
  void
      givenConflictingClaimsWithEqualIat_whenAuthoritativeTieBreakConfirmsLiveClaim_thenNewerLiveClaimWinsAndStaleReplayCannotRevert()
          throws Exception {
    // Given: claims A stored at iat t, and Keycloak's live state is B
    Instant t = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60);
    String subject = UUID.randomUUID().toString();
    String tokenA = claimsA(subject, t);
    assertThat(get(ME, tokenA).statusCode()).isEqualTo(200);
    OIDC.userInfo(subject, "b@example.com", true, "B");
    int lookupsBefore = OIDC.userInfoRequests();
    String tokenB =
        OIDC.token()
            .subject(subject)
            .issuedAt(t)
            .email("b@example.com")
            .emailVerified(true)
            .name("B")
            .sign();

    // When: a conflicting token B with the same whole-second iat, then a replay of A
    HttpResponse<String> responseB = get(ME, tokenB);
    Map<String, Object> afterB = userRow(subject);
    HttpResponse<String> replayA = get(ME, tokenA);

    // Then: the live claim B wins the tie and the replayed A cannot revert it
    assertThat(responseB.statusCode()).as(responseB.body()).isEqualTo(200);
    assertThat(afterB.get("email")).isEqualTo("b@example.com");
    assertThat(afterB.get("display_name")).isEqualTo("B");
    assertThat(replayA.statusCode()).isEqualTo(200);
    assertThat(mapper.readTree(replayA.body()).path("email").asString()).isEqualTo("b@example.com");
    Map<String, Object> row = userRow(subject);
    assertThat(row.get("email")).isEqualTo("b@example.com");
    assertThat(row.get("email_verified")).isEqualTo(true);
    assertThat(row.get("email_claims_conflicted")).isEqualTo(false);
    assertThat(row.get("email_claims_iat")).isEqualTo(Timestamp.from(t));
    assertThat(OIDC.userInfoRequests() - lookupsBefore).isEqualTo(2);
  }

  @Test
  void
      givenConflictingClaimsWithEqualIatAndKeycloakUnreachable_whenProvisioned_thenFailsClosedWithEmailVerifiedFalseUntilResolved()
          throws Exception {
    // Given: two verified users with claims A stored at iat t, and a userinfo endpoint that fails
    Instant t = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(60);
    String settledByNewerToken = UUID.randomUUID().toString();
    String settledByLookup = UUID.randomUUID().toString();
    for (String subject : List.of(settledByNewerToken, settledByLookup)) {
      assertThat(get(ME, claimsA(subject, t)).statusCode()).isEqualTo(200);
    }
    OIDC.userInfoFailing(true);

    // When: a conflicting, verified token B with the same iat for each
    for (String subject : List.of(settledByNewerToken, settledByLookup)) {
      assertThat(get(ME, claimsB(subject, t)).statusCode()).isEqualTo(200);
    }

    // Then: fails closed: the stored email stays, unverified and conflicted, and verified-only
    // routes answer 403
    for (String subject : List.of(settledByNewerToken, settledByLookup)) {
      Map<String, Object> row = userRow(subject);
      assertThat(row.get("email")).as(subject).isEqualTo("a@example.com");
      assertThat(row.get("email_verified")).as(subject).isEqualTo(false);
      assertThat(row.get("email_claims_conflicted")).as(subject).isEqualTo(true);
      assertEmailNotVerified(get(VERIFIED_ONLY, claimsB(subject, t)));
      assertEmailNotVerified(get(VERIFIED_ONLY, claimsA(subject, t)));
    }
    // Then: a strictly newer token settles the first one
    HttpResponse<String> newer = get(VERIFIED_ONLY, claimsB(settledByNewerToken, t.plusSeconds(1)));
    assertThat(newer.statusCode()).as(newer.body()).isEqualTo(200);
    assertThat(userRow(settledByNewerToken).get("email_claims_conflicted")).isEqualTo(false);
    assertThat(userRow(settledByNewerToken).get("email")).isEqualTo("b@example.com");
    // Then: once Keycloak answers again, the live claims settle the second one at the same iat
    OIDC.userInfoFailing(false);
    OIDC.userInfo(settledByLookup, "b@example.com", true, "B");
    HttpResponse<String> live = get(VERIFIED_ONLY, claimsB(settledByLookup, t));
    assertThat(live.statusCode()).as(live.body()).isEqualTo(200);
    Map<String, Object> row = userRow(settledByLookup);
    assertThat(row.get("email")).isEqualTo("b@example.com");
    assertThat(row.get("email_verified")).isEqualTo(true);
    assertThat(row.get("email_claims_conflicted")).isEqualTo(false);
  }

  @Test
  void givenConcurrentFirstRequestsOfOneSubject_whenGetMe_thenExactlyOneUserRow() throws Exception {
    // Given: one token of a new subject
    TokenBuilder token = OIDC.token();
    String signed = token.sign();

    // When: 16 first requests released together
    List<Integer> statuses = Races.race(16, () -> get(ME, signed).statusCode());

    // Then
    assertThat(statuses).hasSize(16).containsOnly(200);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM users WHERE subject = ?", Integer.class, token.subject()))
        .isEqualTo(1);
  }

  // ==================== TOKEN REJECTION (I) ====================

  @Test
  void givenNoAuthorizationHeader_whenCallingEveryConsoleRoute_then401ConsoleProblemDocumented()
      throws Exception {
    // Given: every console operation of docs/openapi.yaml, without a credential
    List<Operation> operations = OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER);

    // When / Then: the documented ConsoleUnauthorized problem, without an error parameter
    for (Operation operation : operations) {
      HttpResponse<String> response =
          send(ContractRequests.request(base, operation, UUID.randomUUID(), null));
      OpenApiContract.expect(response, 401);
      OpenApiContract.expectExample(response, "ConsoleUnauthorized");
      assertThat(response.headers().allValues("WWW-Authenticate"))
          .as("%s", operation)
          .containsExactly(CHALLENGE);
      assertThat(response.headers().allValues("Cache-Control"))
          .as("%s", operation)
          .containsExactly("no-store");
    }
    // GET /v1/console/me (A.2), the eight organization routes (A.3), the four invitation routes
    // (A.4), the seven project and API-key routes (A.5), the 18 mirrors of the machine project
    // routes (A.6), and the account deletion and the organization deactivation (A.7)
    assertThat(operations).hasSize(40);
    assertNoUserRow();
  }

  @Test
  void givenExpiredToken_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given: expired beyond the 30-second clock skew
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    String token =
        OIDC.token().issuedAt(now.minusSeconds(600)).expiresAt(now.minusSeconds(31)).sign();

    // When / Then
    assertConsoleUnauthorized(get(ME, token), INVALID_TOKEN);
  }

  @Test
  void givenTokenNotYetValid_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given: nbf beyond the clock skew
    String token = OIDC.token().notBefore(Instant.now().plusSeconds(120)).sign();

    // When / Then
    assertConsoleUnauthorized(get(ME, token), INVALID_TOKEN);
  }

  @Test
  void givenTokenFromOtherIssuer_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given: signed by the right key but issued by another realm
    String token = OIDC.token().claim("iss", OIDC.baseUrl() + "/realms/master").sign();

    // When / Then
    assertConsoleUnauthorized(get(ME, token), INVALID_TOKEN);
  }

  @Test
  void givenTokenWithoutApiAudience_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given
    String token = OIDC.token().claim("aud", List.of("account")).sign();

    // When / Then
    assertConsoleUnauthorized(get(ME, token), INVALID_TOKEN);
  }

  @Test
  void givenTokenOfOtherClient_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given: an access token of another client of the realm
    String token = OIDC.token().claim("azp", "other-client").sign();

    // When / Then
    assertConsoleUnauthorized(get(ME, token), INVALID_TOKEN);
  }

  @Test
  void givenIdToken_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given: Keycloak's ID token shape: typ ID, audience the client itself
    String token =
        OIDC.token()
            .claim("typ", "ID")
            .claim("aud", TestOidcProvider.AUTHORIZED_PARTY)
            .without("scope")
            .sign();

    // When / Then
    assertConsoleUnauthorized(get(ME, token), INVALID_TOKEN);
  }

  @Test
  void givenUnsignedToken_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given: alg none
    String token = OIDC.token().unsigned();

    // When / Then
    assertConsoleUnauthorized(get(ME, token), INVALID_TOKEN);
  }

  @Test
  void givenHs256TokenKeyedWithPublicKey_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given: the key-confusion attack, HMAC keyed with the published RSA public key
    String token = OIDC.token().hs256WithPublicKey();

    // When / Then
    assertConsoleUnauthorized(get(ME, token), INVALID_TOKEN);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "refresh-token",
        "missing-iat",
        "missing-exp",
        "blank-subject",
        "subject-longer-than-255"
      })
  void givenOtherRejectedToken_whenGetMe_then401ConsoleProblem(String variant) throws Exception {
    // Given: a token shape the decoder's validators refuse
    TokenBuilder token = OIDC.token();
    switch (variant) {
      case "refresh-token" -> token.claim("typ", "Refresh");
      case "missing-iat" -> token.without("iat");
      case "missing-exp" -> token.without("exp");
      case "blank-subject" -> token.subject(" ");
      default -> token.subject("s".repeat(256));
    }

    // When / Then
    assertConsoleUnauthorized(get(ME, token.sign()), INVALID_TOKEN);
  }

  @ParameterizedTest
  @ValueSource(strings = {"Bearer", "Bearer not a token", "Bearer a.b.c", "Bearer ünicode"})
  void givenMalformedBearerHeader_whenGetMe_then401ConsoleProblem(String authorization)
      throws Exception {
    // Given / When
    RawHttpResponse response =
        rawClient.send("GET", ME, Map.of("Authorization", authorization), new byte[0]);

    // Then: a presented but unusable bearer credential
    OpenApiContract.expect(response, "GET", ME, 401);
    assertThat(response.header("WWW-Authenticate")).hasValue(INVALID_TOKEN);
    assertNoUserRow();
  }

  @Test
  void givenAuthorizationHeaderAboveTomcatHeaderCap_whenGetMe_thenTomcatRejectsNever500()
      throws Exception {
    // Given: a bearer credential larger than Tomcat's 8 KiB request-header cap
    String oversized = "Bearer " + OIDC.token().claim("pad", "p".repeat(9 * 1024)).sign();
    int jwksRequests = OIDC.jwksRequests();

    // When
    RawHttpResponse response =
        rawClient.send("GET", ME, Map.of("Authorization", oversized), new byte[0]);

    // Then: Tomcat answers before the application (400 or 431); no token check, no user row
    assertThat(response.status()).as(response.bodyAsString()).isIn(400, 431);
    assertThat(response.bodyAsString()).doesNotContain(oversized.substring(7, 64));
    assertNoUserRow();
    assertThat(OIDC.jwksRequests()).isEqualTo(jwksRequests);
  }

  @Test
  void givenWrongScheme_whenGetMe_then401ConsoleProblemWithoutError() throws Exception {
    // Given: HTTP Basic, which the console chain does not accept
    HttpRequest.Builder request =
        HttpRequest.newBuilder(base.resolve(ME))
            .header("Authorization", "Basic aG9va3JlbGF5OnNlY3JldA==")
            .GET();

    // When / Then: no bearer credential was presented
    assertConsoleUnauthorized(send(request), CHALLENGE);
  }

  @Test
  void givenApiKeyWithoutToken_whenGetMe_then401ConsoleProblem() throws Exception {
    // Given: a valid project API key and no bearer token
    String apiKey = seedApiKey();
    HttpRequest.Builder request =
        HttpRequest.newBuilder(base.resolve(ME)).header("X-Api-Key", apiKey).GET();

    // When / Then: an API key never opens a console route
    assertConsoleUnauthorized(send(request), CHALLENGE);
  }

  @Test
  void givenBearerTokenWithoutApiKey_whenListEndpoints_then401ApiKeyChallenge() throws Exception {
    // Given: a valid console token and no API key
    HttpRequest.Builder request =
        HttpRequest.newBuilder(base.resolve("/v1/endpoints"))
            .header("Authorization", "Bearer " + OIDC.token().sign())
            .GET();

    // When
    HttpResponse<String> response = send(request);

    // Then: a token never opens a machine route
    OpenApiContract.expect(response, 401);
    assertThat(response.headers().firstValue("WWW-Authenticate"))
        .hasValue("ApiKey realm=\"hookrelay\"");
  }

  // ==================== JWKS RETRIEVAL (H.2) ====================

  @Test
  void givenUnknownKidFlood_whenRequested_thenAtMostTwoJwksFetchesPerRefetchInterval()
      throws Exception {
    // Given: the realm's key is cached
    OpenApiContract.expect(get(ME, OIDC.token().sign()), 200);
    int before = OIDC.jwksRequests();
    Instant started = Instant.now();

    // When: 25 tokens, each with another unknown key ID
    List<Integer> statuses = new ArrayList<>();
    for (int request = 0; request < 25; request++) {
      HttpResponse<String> response = get(ME, OIDC.token().signWithUnknownKey());
      assertConsoleUnauthorized(response, INVALID_TOKEN);
      statuses.add(response.statusCode());
    }

    // Then: within one 30-second refetch interval the flood cost at most two JWKS fetches
    assertThat(Duration.between(started, Instant.now())).isLessThan(Duration.ofSeconds(30));
    assertThat(OIDC.jwksRequests() - before).isLessThanOrEqualTo(2);
    assertThat(statuses).containsOnly(401);
  }

  @Test
  void givenJwksUnreachableAndCachedKey_whenGetMe_then200() throws Exception {
    // Given: the key is cached, then Keycloak becomes unreachable
    OpenApiContract.expect(get(ME, OIDC.token().sign()), 200);
    OIDC.unreachable();

    // When: another user's token signed by the cached key
    HttpResponse<String> response = get(ME, OIDC.token().sign());

    // Then
    OpenApiContract.expect(response, 200);
  }

  @Test
  void givenJwksUnreachableAndUnknownKid_whenGetMe_then401NotServerError() throws Exception {
    // Given: Keycloak is unreachable
    OpenApiContract.expect(get(ME, OIDC.token().sign()), 200);
    OIDC.unreachable();
    double failuresBefore = jwksFetchFailures();

    // When: a token whose key is not cached
    HttpResponse<String> response = get(ME, OIDC.token().signWithUnknownKey());

    // Then: fails closed with the console 401, never 500 and never accepted
    assertConsoleUnauthorized(response, INVALID_TOKEN);
    assertThat(jwksFetchFailures()).isGreaterThanOrEqualTo(failuresBefore);
  }

  // ==================== CONTRACT OF MACHINE AND CONSOLE RESPONSES ====================

  @Test
  void givenMachineRoutes_whenCalled_thenNoSpringSecurityHeadersAdded() throws Exception {
    // Given: a project with a key, beside the enabled console
    String apiKey = seedApiKey();
    Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();

    // When: the machine API's 200, 202, 401, 404 and 429 answers
    responses.put("GET /v1/endpoints 200", send(authorized(apiKey, "/v1/endpoints").GET()));
    responses.put(
        "POST /v1/events 202",
        send(
            authorized(apiKey, "/v1/events")
                .header("Content-Type", "application/json")
                .POST(
                    HttpRequest.BodyPublishers.ofString(
                        "{\"eventType\":\"console.test\",\"data\":{}}"))));
    responses.put(
        "GET /v1/endpoints 401", send(HttpRequest.newBuilder(base.resolve("/v1/endpoints")).GET()));
    responses.put("GET /v1/nope 404", send(authorized(apiKey, "/v1/nope").GET()));
    HttpResponse<String> limited = null;
    for (int request = 0; request <= QUOTA && limited == null; request++) {
      HttpResponse<String> response = send(authorized(apiKey, "/v1/endpoints").GET());
      if (response.statusCode() == 429) limited = response;
    }
    responses.put("GET /v1/endpoints 429", limited);

    // Then: each is its documented answer and carries none of Spring Security's headers
    OpenApiContract.expect(responses.get("GET /v1/endpoints 200"), 200);
    OpenApiContract.expect(responses.get("POST /v1/events 202"), 202);
    OpenApiContract.expect(responses.get("GET /v1/endpoints 401"), 401);
    OpenApiContract.expectUnmatched(responses.get("GET /v1/nope 404"), "GET", "/v1/nope", 404);
    assertThat(limited).isNotNull();
    OpenApiContract.expect(limited, 429);
    responses.forEach((name, response) -> {
      for (String header : SPRING_SECURITY_HEADERS) {
        assertThat(response.headers().firstValue(header)).as("%s %s", name, header).isEmpty();
      }
      assertThat(response.headers().allValues("Cache-Control").size())
          .as("%s Cache-Control", name)
          .isLessThanOrEqualTo(1);
    });
  }

  @Test
  void givenConsoleResponse_whenInspected_thenExactlyNoStoreAndDefaultSecurityHeaders()
      throws Exception {
    // Given: a verified and an unverified user
    String verified = OIDC.token().sign();
    String unverified = OIDC.token().emailVerified(false).sign();
    Map<String, HttpResponse<String>> responses = new LinkedHashMap<>();

    // When: the console's 200, 204, 401, 403 and 404 answers
    responses.put("200", get(ME, verified));
    responses.put(
        "204",
        send(
            HttpRequest.newBuilder(base.resolve(NO_CONTENT))
                .header("Authorization", "Bearer " + verified)
                .DELETE()));
    responses.put("401", send(HttpRequest.newBuilder(base.resolve(ME)).GET()));
    responses.put("403", get(VERIFIED_ONLY, unverified));
    responses.put("404", get("/v1/console/does-not-exist", verified));

    // Then: exactly Cache-Control: no-store, nosniff and DENY; no Pragma, Expires, X-XSS-Protection
    // or HSTS
    responses.forEach((status, response) -> {
      assertThat(response.statusCode()).as(response.body()).isEqualTo(Integer.parseInt(status));
      assertThat(response.headers().allValues("Cache-Control"))
          .as(status)
          .containsExactly("no-store");
      assertThat(response.headers().allValues("X-Content-Type-Options"))
          .as(status)
          .containsExactly("nosniff");
      assertThat(response.headers().allValues("X-Frame-Options"))
          .as(status)
          .containsExactly("DENY");
      for (String header :
          List.of("Pragma", "Expires", "X-XSS-Protection", "Strict-Transport-Security")) {
        assertThat(response.headers().firstValue(header)).as("%s %s", status, header).isEmpty();
      }
    });
    OpenApiContract.expect(responses.get("200"), 200);
    OpenApiContract.expect(responses.get("401"), 401);
    assertEmailNotVerified(responses.get("403"));
  }

  @Test
  void givenRequests_whenCounted_thenConsoleOutcomesRecorded() throws Exception {
    // Given
    double authenticated = consoleRequests("authenticated");
    double unauthenticated = consoleRequests("unauthenticated");
    double unverified = consoleRequests("email_unverified");

    // When: one request of each outcome
    OpenApiContract.expect(get(ME, OIDC.token().sign()), 200);
    assertThat(send(HttpRequest.newBuilder(base.resolve(ME)).GET()).statusCode()).isEqualTo(401);
    assertThat(get(VERIFIED_ONLY, OIDC.token().emailVerified(false).sign()).statusCode())
        .isEqualTo(403);

    // Then
    assertThat(consoleRequests("authenticated")).isEqualTo(authenticated + 1);
    assertThat(consoleRequests("unauthenticated")).isEqualTo(unauthenticated + 1);
    assertThat(consoleRequests("email_unverified")).isEqualTo(unverified + 1);
  }

  // ==================== NON-CANONICAL PATHS AND THE FIREWALL (D-A16) ====================

  @ParameterizedTest
  @ValueSource(
      strings = {"/v1;x/console/me", "/v1/console;x/me", "/v1/%63onsole/me", "/v1/console/./me"})
  void givenRawConsolePathWithPathParameter_whenRequested_then400PathRejected(String path)
      throws Exception {
    // Given: a valid token, so only the request-target's form can refuse the request
    Map<String, String> headers = Map.of("Authorization", "Bearer " + OIDC.token().sign());

    // When
    RawHttpResponse response = rawClient.send("GET", path, headers, new byte[0]);

    // Then: the backend refuses the non-canonical console path itself (Caddy answers 404 first)
    OpenApiContract.expectUnmatched(response, "GET", path, 400);
    assertPathRejected(response, path);
    assertNoUserRow();
  }

  @Test
  void givenPathParameterInPrefix_whenValidRequestWithKey_then400PathRejectedProblem()
      throws Exception {
    // Given: a valid key and a valid body on a ;-parameter path (decision D-A16)
    String apiKey = seedApiKey();
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Content-Type", "application/json");
    headers.put("X-Api-Key", apiKey);
    byte[] body = "{\"eventType\":\"console.test\",\"data\":{}}".getBytes();

    // When
    RawHttpResponse response = rawClient.send("POST", "/v1;x/events", headers, body);

    // Then: the firewall's 400 with the admission filter's problem body, and no event
    OpenApiContract.expectUnmatched(response, "POST", "/v1;x/events", 400);
    assertPathRejected(response, "POST /v1;x/events");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM events", Integer.class)).isZero();
  }

  @Test
  void givenHeaderValueWithControlCharacter_whenRequested_then400ProblemBody() throws Exception {
    // Given: NEL (U+0085) in a header the request's handling reads: Authorization on a console
    // route, Idempotency-Key on a machine route; Tomcat passes the obs-text byte through
    String apiKey = seedApiKey();
    Map<String, String> consoleHeaders =
        Map.of("Authorization", "Bearer " + OIDC.token().sign() + "\u0085");
    Map<String, String> machineHeaders = new LinkedHashMap<>();
    machineHeaders.put("Content-Type", "application/json");
    machineHeaders.put("X-Api-Key", apiKey);
    machineHeaders.put("Idempotency-Key", "key\u0085");
    byte[] event = "{\"eventType\":\"console.test\",\"data\":{}}".getBytes();

    // When
    RawHttpResponse console = rawClient.send("GET", ME, consoleHeaders, new byte[0]);
    RawHttpResponse organizations =
        rawClient.send("GET", "/v1/console/organizations", consoleHeaders, new byte[0]);
    RawHttpResponse machine = rawClient.send("POST", "/v1/events", machineHeaders, event);

    // Then: problem bodies, never an empty 400 or a 500
    OpenApiContract.expect(console, "GET", ME, 400);
    assertPathRejected(console, "GET " + ME);
    OpenApiContract.expect(organizations, "GET", "/v1/console/organizations", 400);
    assertPathRejected(organizations, "GET /v1/console/organizations");
    OpenApiContract.expect(machine, "POST", "/v1/events", 400);
    assertThat(machine.header("Cache-Control")).isEmpty();
    JsonNode problem = mapper.readTree(machine.bodyAsString());
    assertThat(problem.path("type").asString()).isEqualTo("about:blank");
    assertThat(problem.path("detail").asString())
        .isEqualTo("Request header or parameter is not acceptable");
    assertThat(machine.bodyAsString()).doesNotContain("key").doesNotContain("\u0085");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM events", Integer.class)).isZero();
    assertNoUserRow();
  }

  // ==================== OPTIONS ====================

  @ParameterizedTest(name = "email verified: {0}")
  @ValueSource(booleans = {true, false})
  void givenValidToken_whenOptionsOnEveryConsolePath_then200AllowWithoutProvisioningOrError(
      boolean emailVerified, CapturedOutput output) throws Exception {
    // Given: every documented console path and its documented methods, and a valid token
    String token = OIDC.token().emailVerified(emailVerified).sign();
    Map<String, Set<String>> methodsByTemplate = new LinkedHashMap<>();
    OpenApiContract.operations(SecurityScheme.CONSOLE_BEARER)
        .forEach(operation ->
            methodsByTemplate
                .computeIfAbsent(operation.pathTemplate(), template -> new TreeSet<>())
                .add(operation.httpMethod()));

    // When / Then: Spring MVC's empty 200 whose Allow lists the path's methods, HEAD with GET, and
    // OPTIONS, with the console's headers; never the 500 of a handler without @ConsolePermission
    for (Map.Entry<String, Set<String>> entry : methodsByTemplate.entrySet()) {
      Operation any =
          new Operation(entry.getValue().iterator().next().toLowerCase(), entry.getKey());
      String path = ContractRequests.path(any, UUID.randomUUID());
      HttpResponse<String> response =
          send(
              HttpRequest.newBuilder(base.resolve(path))
                  .timeout(Duration.ofSeconds(20))
                  .header("Authorization", "Bearer " + token)
                  .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));
      OpenApiContract.expectUnmatched(response, "OPTIONS", path, 200);
      Set<String> expected = new TreeSet<>(entry.getValue());
      if (expected.contains("GET")) expected.add("HEAD");
      expected.add("OPTIONS");
      assertThat(Set.of(response.headers().firstValue("Allow").orElseThrow().split(",")))
          .as("OPTIONS %s", path)
          .containsExactlyInAnyOrderElementsOf(expected);
      assertThat(response.body()).as("OPTIONS %s", path).isEmpty();
      assertThat(response.headers().allValues("Cache-Control"))
          .as("OPTIONS %s", path)
          .containsExactly("no-store");
    }
    assertThat(methodsByTemplate).hasSize(28);

    // Then: no user was provisioned, no request window charged, and nothing was logged as an error
    assertNoUserRow();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM console_request_limits", Integer.class))
        .isZero();
    assertThat(output.getAll())
        .doesNotContain("@ConsolePermission")
        .doesNotContain("Unexpected exception while handling a request");
  }

  @Test
  void givenNoToken_whenOptionsOnConsolePath_then401ConsoleProblem() throws Exception {
    // When: a CORS-style preflight without credentials (the console has no CORS)
    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(base.resolve(ME))
                .timeout(Duration.ofSeconds(20))
                .header("Origin", "https://app.example.com")
                .header("Access-Control-Request-Method", "DELETE")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));

    // Then: the chain's 401 ConsoleUnauthorized problem, and no CORS header
    assertThat(response.statusCode()).isEqualTo(401);
    assertThat(response.headers().allValues("WWW-Authenticate")).containsExactly(CHALLENGE);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.path("type").asString())
        .isEqualTo("urn:hookrelay:problem:console-authentication-required");
    assertThat(problem.path("detail").asString()).isEqualTo("A valid bearer token is required.");
    assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
    assertNoUserRow();
  }

  @Test
  void givenValidToken_whenOptionsOnUnknownConsolePath_then404WithoutProvisioningOrError(
      CapturedOutput output) throws Exception {
    // When
    HttpResponse<String> response =
        send(
            HttpRequest.newBuilder(base.resolve("/v1/console/no-such-route"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Bearer " + OIDC.token().sign())
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()));

    // Then: the not-found problem of an unknown path, without the user checks
    assertThat(response.statusCode()).isEqualTo(404);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo("The requested resource does not exist");
    assertNoUserRow();
    assertThat(output.getAll()).doesNotContain("Unexpected exception while handling a request");
  }

  // ==================== LOGS AND AUTO-CONFIGURATION ====================

  @Test
  void givenTokenInRequest_whenRejected_thenTokenNotInLogs(CapturedOutput output) throws Exception {
    // Given: a rejected, an unusable and an accepted token
    String rejected = OIDC.token().claim("azp", "other-client").sign();
    String unknownKey = OIDC.token().signWithUnknownKey();
    String accepted = OIDC.token().sign();

    // When
    assertConsoleUnauthorized(get(ME, rejected), INVALID_TOKEN);
    assertConsoleUnauthorized(get(ME, unknownKey), INVALID_TOKEN);
    OpenApiContract.expect(get(ME, accepted), 200);

    // Then: neither a token nor its signature segment reached a log line
    for (String token : List.of(rejected, unknownKey, accepted)) {
      String signature = token.substring(token.lastIndexOf('.') + 1);
      assertThat(output.getAll()).doesNotContain(token).doesNotContain(signature);
    }
  }

  @Test
  void givenApplicationStarted_whenLogInspected_thenNoGeneratedSecurityPassword(
      CapturedOutput output) {
    // Given / When: the running application

    // Then: Boot's in-memory user (and its generated password) backs off with the resource
    // server on the classpath
    assertThat(context.getBeanNamesForType(UserDetailsService.class)).isEmpty();
    assertThat(output.getAll()).doesNotContain("Using generated security password");
  }

  // ==================== HELPERS ====================

  private String claimsA(String subject, Instant issuedAt) {
    return OIDC.token()
        .subject(subject)
        .issuedAt(issuedAt)
        .email("a@example.com")
        .emailVerified(true)
        .name("A")
        .sign();
  }

  private String claimsB(String subject, Instant issuedAt) {
    return OIDC.token()
        .subject(subject)
        .issuedAt(issuedAt)
        .email("b@example.com")
        .emailVerified(true)
        .name("B")
        .sign();
  }

  private void assertConsoleUnauthorized(HttpResponse<String> response, String challenge) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(401);
    OpenApiContract.expect(response, 401);
    assertThat(response.headers().allValues("WWW-Authenticate")).containsExactly(challenge);
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.path("type").asString())
        .isEqualTo("urn:hookrelay:problem:console-authentication-required");
    assertThat(problem.path("detail").asString()).isEqualTo("A valid bearer token is required.");
  }

  private void assertEmailNotVerified(HttpResponse<String> response) {
    assertThat(response.statusCode()).as(response.body()).isEqualTo(403);
    assertThat(response.headers().firstValue("Content-Type"))
        .hasValueSatisfying(type -> assertThat(type).startsWith("application/problem+json"));
    JsonNode problem = mapper.readTree(response.body());
    assertThat(problem.path("type").asString())
        .isEqualTo("urn:hookrelay:problem:email-not-verified");
    assertThat(problem.path("title").asString()).isEqualTo("Forbidden");
    assertThat(problem.path("detail").asString())
        .isEqualTo("Verify your email address to continue.");
    assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
  }

  private void assertPathRejected(RawHttpResponse response, String request) {
    assertThat(response.status()).as("%s -> %s", request, response.bodyAsString()).isEqualTo(400);
    JsonNode problem = mapper.readTree(response.bodyAsString());
    assertThat(problem.path("type").asString()).isEqualTo("about:blank");
    assertThat(problem.path("title").asString()).isEqualTo("Bad Request");
    assertThat(problem.path("detail").asString()).as(request).isEqualTo(PATH_REJECTED);
    assertThat(problem.path("timestamp").asString()).isNotBlank();
    assertThat(response.header("Cache-Control")).as(request).hasValue("no-store");
  }

  private void assertNoUserRow() {
    assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Integer.class)).isZero();
  }

  private Map<String, Object> userRow(String subject) {
    return jdbc.queryForMap(
        "SELECT id, identity_provider, email, email_normalized, email_verified, display_name,"
            + " status, email_claims_iat, email_claims_conflicted, last_seen_at,"
            + " xmin::text AS row_version,"
            + " last_seen_at > now() - interval '1 minute' AS recently_seen"
            + " FROM users WHERE subject = ?",
        subject);
  }

  private double consoleRequests(String outcome) {
    return meters.get("hookrelay.console.requests").tag("outcome", outcome).counter().count();
  }

  private double jwksFetchFailures() {
    return meters.get("hookrelay.console.jwks_fetch_failures").counter().count();
  }

  private String seedApiKey() {
    UUID organization = UUID.randomUUID();
    UUID project = UUID.randomUUID();
    UUID apiKeyId = UUID.randomUUID();
    String prefix = apiKeyId.toString().replace("-", "").substring(0, 12);
    String rawKey = "hr_live_" + prefix + "_consoleauthsecret00001";
    jdbc.update("INSERT INTO organizations(id,name) VALUES (?, 'console-auth')", organization);
    jdbc.update(
        "INSERT INTO projects(id,organization_id,name,environment) VALUES (?,?,?,'development')",
        project,
        organization,
        "console-auth-" + project);
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'console',?,?)",
        apiKeyId,
        project,
        prefix,
        ApiKeyAuthService.sha256(rawKey));
    return rawKey;
  }

  private HttpRequest.Builder authorized(String apiKey, String path) {
    return HttpRequest.newBuilder(base.resolve(path))
        .timeout(Duration.ofSeconds(20))
        .header("X-Api-Key", apiKey);
  }

  private HttpResponse<String> get(String path, String token) throws Exception {
    return send(
        HttpRequest.newBuilder(base.resolve(path))
            .timeout(Duration.ofSeconds(20))
            .header("Authorization", "Bearer " + token)
            .GET());
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }
}
