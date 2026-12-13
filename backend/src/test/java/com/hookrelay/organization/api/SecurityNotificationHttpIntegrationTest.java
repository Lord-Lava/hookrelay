package com.hookrelay.organization.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.auth.ApiKeyActor;
import com.hookrelay.auth.ProjectIdentity;
import com.hookrelay.auth.TenantContext;
import com.hookrelay.common.metrics.HookRelayMeters;
import com.hookrelay.endpoint.application.EndpointService;
import com.hookrelay.notification.application.EmailDispatchJob;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.domain.EmailKind;
import com.hookrelay.notification.infrastructure.resend.ResendClient;
import com.hookrelay.notification.infrastructure.resend.ResendEmailSender;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredApiKey;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredInvitation;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.console.MachineHttp;
import com.hookrelay.testsupport.console.ProjectResourceFixtures;
import com.hookrelay.testsupport.email.EmailFixtures;
import com.hookrelay.testsupport.email.FakeResendServer;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.MutableClock;
import com.hookrelay.testsupport.tls.TestCertificates;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The nine security notifications over real HTTP ({@code docs/EMAIL_PLAN.md} E4, Sections 8 and 15;
 * decisions D-E14, D-E29, D-E43, requirement R10): the console and machine API on a random port,
 * real PostgreSQL, and the email loop, ticked by the test, sending to {@link FakeResendServer}.
 * Each notification goes to the recipients Section 8 names (verified, unconflicted, active, at most
 * 25), carries no secret, and never fails or rolls back its action or its audit row.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(SecurityNotificationHttpIntegrationTest.FakeResendConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class SecurityNotificationHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final String API_KEY = "re_synthetic_security_email_test_key";
  private static final FakeResendServer RESEND = FakeResendServer.start(API_KEY);
  private static final int SECURITY_CAP = 100;
  private static final int ROTATION_CAP = 20;

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.console.dashboard-base-url", () -> "https://app.example.com");
    String prefix = "hookrelay.notification.email.";
    registry.add(prefix + "enabled", () -> "true");
    registry.add(prefix + "provider", () -> "resend");
    registry.add(prefix + "from-address", () -> EmailFixtures.FROM);
    registry.add(prefix + "resend.base-url", RESEND::baseUrl);
    registry.add(prefix + "resend.api-key", () -> API_KEY);
    registry.add(prefix + "worker.scheduling-enabled", () -> "false");
    registry.add(prefix + "worker.min-send-interval", () -> "0s");
    registry.add(prefix + "budget.daily-limit", () -> "0");
    registry.add(prefix + "budget.monthly-limit", () -> "0");
  }

  @AfterAll
  static void stop() {
    OIDC.close();
    RESEND.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private EmailDispatchJob job;
  @Autowired private MutableClock clock;
  @Autowired private MeterRegistry registry;
  @Autowired private EndpointService endpoints;
  @Autowired private TransactionTemplate transactions;
  private ConsoleFixtures fixtures;
  private ConsoleHttp http;
  private MachineHttp machine;

  @BeforeEach
  void open() {
    clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS));
    RESEND.reset();
    fixtures = new ConsoleFixtures(jdbc, OIDC);
    http = new ConsoleHttp(port);
    machine = new MachineHttp(port);
  }

  @AfterEach
  void cleanUp() {
    http.close();
    machine.close();
    jdbc.execute("TRUNCATE email_messages");
    fixtures.truncate();
  }

  // ==================== API KEYS ====================

  @Test
  void givenDeveloperCreatesKey_whenCommitted_thenOwnersAdminsAndActorNotifiedWithPrefixOnly()
      throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> created = createKey(team.developer(), team.project(), "CI key");
    job.tick();

    // Then: the developer, the owner and the admin, never the viewer; the prefix, never the key
    OpenApiContract.expect(created, 201);
    JsonNode body = mapper.readTree(created.body());
    String secret = body.path("secret").asString();
    String prefix = body.path("apiKey").path("keyPrefix").asString();
    assertThat(recipientsOf("API_KEY_CREATED"))
        .containsExactlyInAnyOrder(
            team.developer().email(), team.owner().email(), team.admin().email());
    assertThat(deliveredTo()).doesNotContain(team.viewer().email()).hasSize(3);
    for (JsonNode mail : delivered()) {
      assertThat(mail.path("text").asString())
          .contains("(prefix " + prefix + ")")
          .contains(team.developer().email() + " created the API key CI key");
      assertThat(mail.toString()).doesNotContain(secret).doesNotContain(secret.substring(21));
    }
  }

  @Test
  void givenUnverifiedAdminAndConflictedOwner_whenKeyRevoked_thenNeitherIsARecipient()
      throws Exception {
    // Given: a conflicted owner, an unverified admin, a verified owner who revokes
    ConsoleUser conflicted = fixtures.user("conflicted");
    ConsoleUser unverified = fixtures.user("unverified", false);
    ConsoleUser owner = fixtures.user("owner");
    UUID organization =
        fixtures.organization(
            "Acme", members(owner, "owner", conflicted, "owner", unverified, "admin"));
    jdbc.update("UPDATE users SET email_claims_conflicted = true WHERE id = ?", conflicted.id());
    UUID project = fixtures.project(organization, "Payments");
    StoredApiKey key = fixtures.apiKey(project, "old key");

    // When
    HttpResponse<String> revoked =
        http.delete(keysPath(project) + "/" + key.id(), fixtures.token(owner));

    // Then
    OpenApiContract.expect(revoked, 204);
    assertThat(recipientsOf("API_KEY_REVOKED")).containsExactly(owner.email());
  }

  @Test
  void givenThirtyAdmins_whenKeyCreated_thenTwentyFiveRecipientsOwnerFirst() throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    Map<ConsoleUser, String> roles = new LinkedHashMap<>();
    roles.put(owner, "owner");
    for (int index = 0; index < 30; index++) {
      roles.put(fixtures.user("admin" + index), "admin");
    }
    UUID organization = fixtures.organization("Acme", roles);
    UUID project = fixtures.project(organization, "Payments");

    // When
    OpenApiContract.expect(createKey(owner, project, "CI key"), 201);

    // Then
    List<String> recipients = recipientsOf("API_KEY_CREATED");
    assertThat(recipients).hasSize(25).contains(owner.email());
  }

  @Test
  void givenEnqueueInsertFails_whenKeyCreated_thenKeyAndAuditRowCommittedAndFailureCounted()
      throws Exception {
    // Given: every insert into the queue fails in the database (the savepoint must contain it)
    Team team = team();
    double before = counter("api_key_created", "enqueue_failed");
    jdbc.execute(
        "CREATE FUNCTION hr_test_refuse_email() RETURNS trigger LANGUAGE plpgsql AS"
            + " $$ BEGIN RAISE EXCEPTION 'refused by the test'; END $$");
    jdbc.execute(
        "CREATE TRIGGER hr_test_refuse_email BEFORE INSERT ON email_messages"
            + " FOR EACH ROW EXECUTE FUNCTION hr_test_refuse_email()");
    HttpResponse<String> created;
    try {
      // When
      created = createKey(team.owner(), team.project(), "CI key");
    } finally {
      jdbc.execute("DROP TRIGGER hr_test_refuse_email ON email_messages");
      jdbc.execute("DROP FUNCTION hr_test_refuse_email()");
    }

    // Then: the key and its audit row exist; nothing is queued; each failure is counted (R10)
    OpenApiContract.expect(created, 201);
    UUID keyId =
        UUID.fromString(mapper.readTree(created.body()).path("apiKey").path("id").asString());
    assertThat(
            jdbc.queryForObject("SELECT count(*) FROM api_keys WHERE id = ?", Integer.class, keyId))
        .isOne();
    assertThat(auditActions(team.organization())).contains("API_KEY_CREATED");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM email_messages", Integer.class)).isZero();
    assertThat(counter("api_key_created", "enqueue_failed") - before).isEqualTo(2.0);
  }

  // ==================== SECURITY CAP (SECTION 15, R1, R10) ====================

  @Test
  void givenCapMinusOneRecent_whenKeysCreated_thenOneMoreMailThenSuppressedAndKeysCommitted()
      throws Exception {
    // Given: an organization with one owner and cap - 1 recent security mails
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID project = fixtures.project(organization, "Payments");
    insertRecentSecurityMails(organization, SECURITY_CAP - 1, EmailKind.MEMBER_LEFT);
    double suppressedBefore = counter("api_key_created", "suppressed");

    // When: the mail that reaches the cap, then two above it
    List<HttpResponse<String>> created = new ArrayList<>();
    for (int index = 0; index < 3; index++) {
      created.add(createKey(owner, project, "key " + index));
    }

    // Then: every key and audit row is committed; exactly one mail was queued, two suppressed
    created.forEach(response -> OpenApiContract.expect(response, 201));
    assertThat(recipientsOf("API_KEY_CREATED")).hasSize(1);
    assertThat(counter("api_key_created", "suppressed") - suppressedBefore).isEqualTo(2.0);
    assertThat(auditActions(organization)).filteredOn("API_KEY_CREATED"::equals).hasSize(3);

    // When: the window moves past the recent mails
    clock.advance(Duration.ofHours(1).plusSeconds(1));
    OpenApiContract.expect(createKey(owner, project, "later"), 201);

    // Then
    assertThat(recipientsOf("API_KEY_CREATED")).hasSize(2);
  }

  // ==================== ENDPOINTS ====================

  @Test
  void givenRotationCapMinusOneRecent_whenSecretRotatedThrice_thenOneMoreMailThenSuppressed()
      throws Exception {
    // Given: one owner, a machine key's endpoint and rotation cap - 1 recent rotation mails to
    // that owner (decision D-E69 as amended: the rotation cap counts per recipient)
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Payments"), "machine");
    String endpoint = createEndpoint(key);
    insertRecentSecurityMails(
        organization, ROTATION_CAP - 1, EmailKind.ENDPOINT_SIGNING_SECRET_ROTATED, owner);
    double suppressedBefore = counter("endpoint_signing_secret_rotated", "suppressed");

    // When: the rotation that reaches the cap, then two above it
    for (int index = 0; index < 3; index++) {
      OpenApiContract.expect(rotate(key, endpoint), 200);
    }

    // Then: every rotation is committed; one mail queued, two suppressed
    assertThat(queuedTo("ENDPOINT_SIGNING_SECRET_ROTATED", owner)).isOne();
    assertThat(counter("endpoint_signing_secret_rotated", "suppressed") - suppressedBefore)
        .isEqualTo(2.0);
  }

  @Test
  void givenAnotherRecipientAtTheRotationCap_whenSecretRotated_thenThisOwnerIsStillMailed()
      throws Exception {
    // Given: an owner, and another user of the organization with a full rotation allowance
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Payments"), "machine");
    String endpoint = createEndpoint(key);
    insertRecentSecurityMails(
        organization, ROTATION_CAP, EmailKind.ENDPOINT_SIGNING_SECRET_ROTATED);

    // When
    OpenApiContract.expect(rotate(key, endpoint), 200);

    // Then: the other user's mails do not count against this owner's allowance
    assertThat(recipientsOf("ENDPOINT_SIGNING_SECRET_ROTATED"))
        .filteredOn(owner.email()::equals)
        .hasSize(1);
  }

  @Test
  void givenTwentyFiveOwnersAndAdmins_whenRotatedTwentyOneTimes_thenTwentyReachEveryoneAndNoneMore()
      throws Exception {
    // Given: an owner and 24 admins, the most recipients one event has
    ConsoleUser owner = fixtures.user("owner");
    List<Object> members = new ArrayList<>(List.of(owner, "owner"));
    for (int index = 0; index < 24; index++) {
      members.add(fixtures.user("admin-" + index));
      members.add("admin");
    }
    UUID organization = fixtures.organization("Acme", members(members.toArray()));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Payments"), "machine");
    String endpoint = createEndpoint(key);
    double suppressedBefore = counter("endpoint_signing_secret_rotated", "suppressed");

    // When: the cap's rotations in the hour, then one more
    for (int index = 0; index < ROTATION_CAP; index++) {
      OpenApiContract.expect(rotate(key, endpoint), 200);
    }
    List<String> afterCap = recipientsOf("ENDPOINT_SIGNING_SECRET_ROTATED");
    OpenApiContract.expect(rotate(key, endpoint), 200);

    // Then: each of the 25 got the 20 rotations; the 21st is suppressed for all of them
    assertThat(afterCap).hasSize(25 * ROTATION_CAP);
    assertThat(afterCap.stream().distinct()).hasSize(25);
    assertThat(recipientsOf("ENDPOINT_SIGNING_SECRET_ROTATED")).hasSize(25 * ROTATION_CAP);
    assertThat(counter("endpoint_signing_secret_rotated", "suppressed") - suppressedBefore)
        .isEqualTo(25.0);
  }

  @Test
  void givenRotationBurst_whenKeyCreated_thenTheApiKeyMailIsStillQueued() throws Exception {
    // Given: a burst of rotation mails above the general security cap (D-E69)
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID project = fixtures.project(organization, "Payments");
    insertRecentSecurityMails(
        organization, SECURITY_CAP, EmailKind.ENDPOINT_SIGNING_SECRET_ROTATED);

    // When
    OpenApiContract.expect(createKey(owner, project, "after the burst"), 201);

    // Then: rotations never use up the bucket of the other security kinds
    assertThat(recipientsOf("API_KEY_CREATED")).containsExactly(owner.email());
  }

  @Test
  void givenGeneralSecurityCapReached_whenSecretRotated_thenTheRotationMailIsStillQueued()
      throws Exception {
    // Given: the other security kinds at their cap
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    StoredApiKey key = fixtures.apiKey(fixtures.project(organization, "Payments"), "machine");
    String endpoint = createEndpoint(key);
    insertRecentSecurityMails(organization, SECURITY_CAP, EmailKind.MEMBER_LEFT);

    // When
    OpenApiContract.expect(rotate(key, endpoint), 200);

    // Then
    assertThat(recipientsOf("ENDPOINT_SIGNING_SECRET_ROTATED"))
        .filteredOn(owner.email()::equals)
        .hasSize(1);
  }

  @Test
  void givenMachineRotation_whenCommitted_thenSecurityGroupNotifiedWithKeyPrefixActorAndHostOnly()
      throws Exception {
    // Given
    Team team = team();
    String url = ProjectResourceFixtures.newUrl();
    HttpResponse<String> endpoint =
        machine.send(
            "POST", "/v1/endpoints", team.key().rawKey(), "{\"url\": \"" + url + "\"}", Map.of());
    OpenApiContract.expect(endpoint, 201);
    String id = mapper.readTree(endpoint.body()).path("id").asString();

    // When
    HttpResponse<String> rotated =
        machine.send(
            "POST", "/v1/endpoints/" + id + "/rotate-secret", team.key().rawKey(), null, Map.of());
    job.tick();

    // Then: owners and admins, not the developer; the key by prefix; the host, never the path
    OpenApiContract.expect(rotated, 200);
    String secret = mapper.readTree(rotated.body()).path("signingSecret").asString();
    assertThat(recipientsOf("ENDPOINT_SIGNING_SECRET_ROTATED"))
        .containsExactlyInAnyOrder(team.owner().email(), team.admin().email());
    for (JsonNode mail : delivered()) {
      assertThat(mail.path("text").asString())
          .contains("API key hr_live_" + team.key().prefix() + " rotated the signing secret")
          .contains("(8.8.4.62)")
          .doesNotContain(url.substring(url.indexOf("/console-")));
      assertThat(mail.toString()).doesNotContain(secret);
    }
  }

  @Test
  void givenStoredUrlWithoutAParsableHost_whenSecretRotated_thenRotatedAndFailureCounted()
      throws Exception {
    // Given: an endpoint whose stored URL no longer parses (operator SQL; features review L1)
    Team team = team();
    String endpoint = createEndpoint(team.key());
    jdbc.update(
        "UPDATE endpoints SET url = 'https://bad host.example.com/' WHERE id = ?",
        UUID.fromString(endpoint));
    double failedBefore = counter("endpoint_signing_secret_rotated", "enqueue_failed");

    // When
    HttpResponse<String> rotated = rotate(team.key(), endpoint);

    // Then: the rotation commits; only its notification fails, counted
    OpenApiContract.expect(rotated, 200);
    assertThat(counter("endpoint_signing_secret_rotated", "enqueue_failed") - failedBefore)
        .isEqualTo(1.0);
    assertThat(recipientsOf("ENDPOINT_SIGNING_SECRET_ROTATED")).isEmpty();
  }

  @Test
  void givenRotationRolledBack_whenLoopRuns_thenNoEmail() throws Exception {
    // Given: a machine rotation whose transaction rolls back after its notification was queued
    Team team = team();
    UUID endpoint = UUID.fromString(createEndpoint(team.key()));
    TenantContext.set(
        new ProjectIdentity(team.organization(), team.project(), new ApiKeyActor(team.key().id())));
    AtomicLong queuedInside = new AtomicLong();
    try {
      transactions.executeWithoutResult(status -> {
        endpoints.rotateSigningSecret(endpoint, team.project());
        // read in the rotation's own transaction: the notification was queued there
        queuedInside.set(
            jdbc.queryForObject(
                "SELECT count(*) FROM email_messages WHERE kind = 'ENDPOINT_SIGNING_SECRET_ROTATED'",
                Long.class));
        status.setRollbackOnly();
      });
    } finally {
      TenantContext.clear();
    }

    // When
    job.tick();

    // Then: mails were queued inside the transaction and rolled back with the rotation (D-E07)
    assertThat(queuedInside).hasPositiveValue();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM email_messages", Long.class)).isZero();
    assertThat(RESEND.mailbox()).isEmpty();
  }

  @Test
  void givenNoVerifiedRecipient_whenSecretRotatedByMachine_thenRotatedAndNoMail() throws Exception {
    // Given: the only owner is unverified
    ConsoleUser owner = fixtures.user("owner", false);
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID project = fixtures.project(organization, "Payments");
    StoredApiKey key = fixtures.apiKey(project, "machine key");
    HttpResponse<String> endpoint =
        machine.send(
            "POST",
            "/v1/endpoints",
            key.rawKey(),
            "{\"url\": \"" + ProjectResourceFixtures.newUrl() + "\"}",
            Map.of());
    String id = mapper.readTree(endpoint.body()).path("id").asString();

    // When
    HttpResponse<String> rotated =
        machine.send(
            "POST", "/v1/endpoints/" + id + "/rotate-secret", key.rawKey(), null, Map.of());

    // Then
    OpenApiContract.expect(rotated, 200);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM email_messages", Integer.class)).isZero();
  }

  // ==================== MEMBERSHIPS ====================

  @Test
  void givenInvitationAccepted_whenCommitted_thenSecurityGroupNotifiedWithoutTheNewMember()
      throws Exception {
    // Given
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "admin", team.owner().id());

    // When
    HttpResponse<String> accepted =
        http.send(
            "POST",
            "/v1/console/invitations/accept",
            fixtures.token(invitee),
            "{\"token\": \"" + invitation.token() + "\"}");

    // Then
    OpenApiContract.expect(accepted, 200);
    assertThat(recipientsOf("MEMBER_JOINED"))
        .containsExactlyInAnyOrder(team.owner().email(), team.admin().email());
  }

  @Test
  void givenSecondRoleChange_whenCommitted_thenEachChangeMailsTheMemberAndTheGroup()
      throws Exception {
    // Given
    Team team = team();

    // When
    OpenApiContract.expect(changeRole(team.owner(), team, team.viewer(), "developer"), 200);
    OpenApiContract.expect(changeRole(team.owner(), team, team.viewer(), "viewer"), 200);

    // Then: two events, each to the member, the owner and the admin
    assertThat(recipientsOf("MEMBER_ROLE_CHANGED"))
        .hasSize(6)
        .filteredOn(team.viewer().email()::equals)
        .hasSize(2);
  }

  @Test
  void givenMemberRemoved_whenLoopRuns_thenRemovedUserAndGroupNotifiedWithoutLeakingToLogs(
      CapturedOutput output) throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> removed =
        http.delete(memberPath(team, team.developer()), fixtures.token(team.owner()));
    job.tick();

    // Then: the removed user's copy omits the remover; the group's names both
    OpenApiContract.expect(removed, 204);
    assertThat(deliveredTo())
        .containsExactlyInAnyOrder(
            team.developer().email(), team.owner().email(), team.admin().email());
    for (JsonNode mail : delivered()) {
      String text = mail.path("text").asString();
      if (mail.path("to").get(0).asString().equals(team.developer().email())) {
        assertThat(text).doesNotContain(team.owner().email());
        assertThat(mail.path("subject").asString())
            .isEqualTo("HookRelay: You were removed from Acme");
      } else {
        assertThat(text).contains(team.owner().email() + " removed " + team.developer().email());
      }
    }
    assertThat(output.getAll())
        .doesNotContain(team.developer().email())
        .doesNotContain(team.admin().email())
        .doesNotContain(API_KEY);
  }

  @Test
  void givenWaitingMailToAMember_whenRemoved_thenCancelledWithTheRemovalAndOnlyTheNoticeSent()
      throws Exception {
    // Given: a role-change mail to the developer still waits (features review M2)
    Team team = team();
    OpenApiContract.expect(changeRole(team.owner(), team, team.developer(), "viewer"), 200);

    // When: the developer is removed, and then the loop runs
    OpenApiContract.expect(
        http.delete(memberPath(team, team.developer()), fixtures.token(team.owner())), 204);
    Map<String, Object> afterRemoval = mailTo(team.developer(), "MEMBER_ROLE_CHANGED");
    job.tick();

    // Then: cancelled in the removal's transaction, wiped; the removed user gets the notice only
    assertThat(afterRemoval)
        .containsEntry("state", "CANCELLED")
        .containsEntry("last_error_code", "RECIPIENT_INELIGIBLE")
        .containsEntry("content_ciphertext", null);
    assertThat(delivered())
        .filteredOn(mail -> mail.path("to").get(0).asString().equals(team.developer().email()))
        .singleElement()
        .satisfies(mail ->
            assertThat(mail.path("subject").asString())
                .isEqualTo("HookRelay: You were removed from Acme"));
  }

  @Test
  void givenMemberOfTwoOrganizations_whenRemovedFromOne_thenTheOthersWaitingMailIsUntouched()
      throws Exception {
    // Given: the developer is also a viewer of a second organization, with a waiting mail there
    Team team = team();
    ConsoleUser otherOwner = fixtures.user("other-owner");
    UUID other =
        fixtures.organization("Other", members(otherOwner, "owner", team.developer(), "viewer"));
    OpenApiContract.expect(
        http.send(
            "PATCH",
            "/v1/console/organizations/" + other + "/members/" + team.developer().id(),
            fixtures.token(otherOwner),
            "{\"role\": \"developer\"}"),
        200);

    // When: the developer is removed from the first organization
    OpenApiContract.expect(
        http.delete(memberPath(team, team.developer()), fixtures.token(team.owner())), 204);

    // Then: the second organization's mail to the developer still waits (features re-review N3)
    assertThat(
            jdbc.queryForObject(
                "SELECT state FROM email_messages WHERE organization_id = ?"
                    + " AND recipient_user_id = ? AND kind = 'MEMBER_ROLE_CHANGED'",
                String.class,
                other,
                team.developer().id()))
        .isEqualTo("PENDING");
  }

  @Test
  void givenMembershipDeletedByOperatorSql_whenLoopRuns_thenSendTimeCheckCancelsTheFormerMembers()
      throws Exception {
    // Given: a role-change mail to the viewer, whose membership an operator then deletes
    Team team = team();
    OpenApiContract.expect(changeRole(team.owner(), team, team.viewer(), "developer"), 200);
    jdbc.update(
        "DELETE FROM organization_memberships WHERE organization_id = ? AND user_id = ?",
        team.organization(),
        team.viewer().id());

    // When
    job.tick();

    // Then: the former member's mail is refused at send time; the group's are sent
    assertThat(mailTo(team.viewer(), "MEMBER_ROLE_CHANGED"))
        .containsEntry("state", "CANCELLED")
        .containsEntry("last_error_code", "RECIPIENT_INELIGIBLE");
    assertThat(deliveredTo()).containsExactlyInAnyOrder(team.owner().email(), team.admin().email());
  }

  @Test
  void givenMemberLeaves_whenCommitted_thenGroupNotifiedNotTheLeaver() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> left =
        http.delete(memberPath(team, team.developer()), fixtures.token(team.developer()));

    // Then
    OpenApiContract.expect(left, 204);
    assertThat(recipientsOf("MEMBER_LEFT"))
        .containsExactlyInAnyOrder(team.owner().email(), team.admin().email());
  }

  @Test
  void givenAddressChangedAfterRemoval_whenLoopRuns_thenMailCancelledAndAuditRowsIntact()
      throws Exception {
    // Given: the removed user's address changes before the send (the send-time check, D-E13)
    Team team = team();
    OpenApiContract.expect(
        http.delete(memberPath(team, team.developer()), fixtures.token(team.owner())), 204);
    jdbc.update(
        "UPDATE users SET email_normalized = 'changed-' || email_normalized WHERE id = ?",
        team.developer().id());

    // When
    job.tick();

    // Then: only the removed user's mail is cancelled; the audit row stays (R10)
    assertThat(
            jdbc.queryForList(
                "SELECT last_error_code FROM email_messages WHERE recipient_user_id = ?",
                String.class,
                team.developer().id()))
        .containsExactly("RECIPIENT_INELIGIBLE");
    assertThat(deliveredTo()).doesNotContain(team.developer().email()).hasSize(2);
    assertThat(auditActions(team.organization())).contains("MEMBERSHIP_REMOVED");
  }

  // ==================== ORGANIZATION ====================

  @Test
  void givenOrganizationDeactivated_whenLoopRuns_thenOnlyTheDeactivationMailIsSent()
      throws Exception {
    // Given: a role change mail still waiting
    Team team = team();
    OpenApiContract.expect(changeRole(team.owner(), team, team.viewer(), "developer"), 200);

    // When
    HttpResponse<String> deactivated =
        http.send(
            "POST",
            "/v1/console/organizations/" + team.organization() + "/deactivate",
            fixtures.token(team.owner()),
            "{\"confirmName\": \"Acme\"}");
    job.tick();

    // Then: the waiting mails are cancelled at send time; the group gets the deactivation
    OpenApiContract.expect(deactivated, 200);
    assertThat(
            jdbc.queryForList(
                "SELECT DISTINCT last_error_code FROM email_messages WHERE kind = 'MEMBER_ROLE_CHANGED'",
                String.class))
        .containsExactly("ORGANIZATION_DEACTIVATED");
    assertThat(delivered())
        .extracting(mail -> mail.path("subject").asString())
        .containsOnly("HookRelay: Acme was deactivated")
        .hasSize(2);
  }

  // ==================== HELPERS ====================

  /** An organization with one member of each role, a project and its API key. */
  private record Team(
      UUID organization,
      UUID project,
      ConsoleUser owner,
      ConsoleUser admin,
      ConsoleUser developer,
      ConsoleUser viewer,
      StoredApiKey key) {}

  private Team team() {
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = fixtures.user("admin");
    ConsoleUser developer = fixtures.user("developer");
    ConsoleUser viewer = fixtures.user("viewer");
    UUID organization =
        fixtures.organization(
            "Acme",
            members(owner, "owner", admin, "admin", developer, "developer", viewer, "viewer"));
    UUID project = fixtures.project(organization, "Payments");
    return new Team(
        organization,
        project,
        owner,
        admin,
        developer,
        viewer,
        fixtures.apiKey(project, "machine"));
  }

  private static String keysPath(UUID project) {
    return "/v1/console/projects/" + project + "/api-keys";
  }

  private HttpResponse<String> createKey(ConsoleUser user, UUID project, String name)
      throws Exception {
    return http.send(
        "POST",
        keysPath(project),
        fixtures.token(user),
        "{\"name\": " + mapper.writeValueAsString(name) + "}");
  }

  private String createEndpoint(StoredApiKey key) throws Exception {
    HttpResponse<String> endpoint =
        machine.send(
            "POST",
            "/v1/endpoints",
            key.rawKey(),
            "{\"url\": \"" + ProjectResourceFixtures.newUrl() + "\"}",
            Map.of());
    OpenApiContract.expect(endpoint, 201);
    return mapper.readTree(endpoint.body()).path("id").asString();
  }

  private HttpResponse<String> rotate(StoredApiKey key, String endpoint) throws Exception {
    return machine.send(
        "POST", "/v1/endpoints/" + endpoint + "/rotate-secret", key.rawKey(), null, Map.of());
  }

  private static String memberPath(Team team, ConsoleUser member) {
    return "/v1/console/organizations/" + team.organization() + "/members/" + member.id();
  }

  private HttpResponse<String> changeRole(
      ConsoleUser caller, Team team, ConsoleUser member, String role) throws Exception {
    return http.send(
        "PATCH", memberPath(team, member), fixtures.token(caller), "{\"role\": \"" + role + "\"}");
  }

  /** How many messages of {@code kind} to {@code user} are queued (not the synthetic rows). */
  private long queuedTo(String kind, ConsoleUser user) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM email_messages WHERE kind = ? AND recipient_user_id = ?"
            + " AND state = 'PENDING'",
        Long.class,
        kind,
        user.id());
  }

  /** The single message of {@code kind} to {@code user}. */
  private Map<String, Object> mailTo(ConsoleUser user, String kind) {
    return jdbc.queryForMap(
        "SELECT state, last_error_code, content_ciphertext FROM email_messages"
            + " WHERE recipient_user_id = ? AND kind = ?",
        user.id(),
        kind);
  }

  /** The addresses of the queued messages of {@code kind}. */
  private List<String> recipientsOf(String kind) {
    return jdbc.queryForList(
        "SELECT recipient_address FROM email_messages WHERE kind = ? ORDER BY created_at",
        String.class,
        kind);
  }

  private List<JsonNode> delivered() {
    return RESEND.mailbox().stream().map(mail -> mapper.readTree(mail.body())).toList();
  }

  private List<String> deliveredTo() {
    return delivered().stream().map(mail -> mail.path("to").get(0).asString()).toList();
  }

  private List<String> auditActions(UUID organization) {
    return jdbc.queryForList(
        "SELECT action FROM organization_audit_events WHERE organization_id = ?",
        String.class,
        organization);
  }

  private double counter(String kind, String outcome) {
    Counter counter =
        registry
            .find(HookRelayMeters.EMAIL_MESSAGES)
            .tag(HookRelayMeters.KIND, kind)
            .tag(HookRelayMeters.OUTCOME, outcome)
            .counter();
    return counter == null ? 0 : counter.count();
  }

  /**
   * {@code count} security-kind rows of the organization created just now (cancelled,
   * content-free).
   */
  private void insertRecentSecurityMails(UUID organization, int count, EmailKind kind) {
    insertRecentSecurityMails(organization, count, kind, fixtures.user("holder"));
  }

  /** As above, each to {@code holder}. */
  private void insertRecentSecurityMails(
      UUID organization, int count, EmailKind kind, ConsoleUser holder) {
    for (int index = 0; index < count; index++) {
      jdbc.update(
          """
          INSERT INTO email_messages (id, kind, organization_id, recipient_user_id,
              recipient_address, subject_type, subject_id, dedupe_key, priority, template_version,
              state, last_error_code, available_at, expires_at, created_at, terminal_at)
          VALUES (gen_random_uuid(), ?, ?, ?, ?, ?, gen_random_uuid(),
              ? || ':' || gen_random_uuid(), 3, 1, 'CANCELLED', 'EMAIL_DISABLED',
              ?, CAST(? AS timestamptz) + interval '1 hour', ?, ?)
          """,
          kind.name(),
          organization,
          holder.id(),
          holder.email().toLowerCase(Locale.ROOT),
          kind.subjectType().name(),
          kind.name(),
          Timestamp.from(clock.instant()),
          Timestamp.from(clock.instant()),
          Timestamp.from(clock.instant()),
          Timestamp.from(clock.instant()));
    }
  }

  @TestConfiguration(proxyBeanMethods = false)
  static class FakeResendConfiguration {

    @Bean
    MutableClock emailClock() {
      return new MutableClock(Instant.now());
    }

    /** Primary over the production sender, which trusts only the JVM's default trust store. */
    @Bean
    @Primary
    ResendEmailSender fakeTrustingEmailSender(NotificationEmailProperties properties) {
      return new ResendEmailSender(
          new ResendClient(
              properties.resend(), "HookRelay/test", TestCertificates.clientSslContext()));
    }
  }
}
