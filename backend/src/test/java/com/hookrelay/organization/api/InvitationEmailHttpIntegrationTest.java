package com.hookrelay.organization.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.notification.application.EmailDispatchJob;
import com.hookrelay.notification.application.NotificationEmailProperties;
import com.hookrelay.notification.infrastructure.resend.ResendClient;
import com.hookrelay.notification.infrastructure.resend.ResendEmailSender;
import com.hookrelay.organization.application.OrganizationOffboardingAdapter;
import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.email.EmailFixtures;
import com.hookrelay.testsupport.email.FakeResendServer;
import com.hookrelay.testsupport.email.FakeResendServer.Answer;
import com.hookrelay.testsupport.email.InvitationMailbox;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.MutableClock;
import com.hookrelay.testsupport.tls.TestCertificates;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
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
import tools.jackson.databind.node.ObjectNode;

/**
 * Invitation emails end to end over real HTTP ({@code docs/EMAIL_PLAN.md} E3, Sections 8, 10.1 and
 * 15; requirements R6 and R7): the console on a random port against {@link TestOidcProvider}, real
 * PostgreSQL, and the email dispatch loop sending to {@link FakeResendServer} over HTTPS. The loop
 * is not scheduled; each test runs its ticks on the application clock ({@link MutableClock}), so
 * reminders and the recipient window are reached without waiting. The recipient caps are the
 * documented defaults: 3 invitation emails to one address from one organization and 10 from all
 * organizations per 24 hours.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(InvitationEmailHttpIntegrationTest.FakeResendConfiguration.class)
@ExtendWith(OutputCaptureExtension.class)
class InvitationEmailHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final String API_KEY = "re_synthetic_invitation_email_test_key";
  private static final FakeResendServer RESEND = FakeResendServer.start(API_KEY);
  private static final String DASHBOARD = "https://app.example.com";
  private static final String ACCEPT = "/v1/console/invitations/accept";
  private static final int PER_ORGANIZATION_ADDRESS = 3;
  private static final int PER_ADDRESS = 10;
  private static final Duration REMINDER_AFTER = Duration.ofHours(72);
  private static final Duration RECIPIENT_WINDOW = Duration.ofHours(24);

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.console.dashboard-base-url", () -> DASHBOARD);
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
  @Autowired private EmailContentCipher cipher;
  @Autowired private EmailDispatchJob job;
  @Autowired private MutableClock clock;
  @Autowired private OrganizationOffboardingAdapter offboarding;
  @Autowired private TransactionTemplate transactions;
  private ConsoleFixtures fixtures;
  private ConsoleHttp http;

  @BeforeEach
  void open() {
    clock.set(Instant.now().truncatedTo(ChronoUnit.SECONDS));
    RESEND.reset();
    fixtures = new ConsoleFixtures(jdbc, OIDC);
    http = new ConsoleHttp(port);
  }

  @AfterEach
  void cleanUp() {
    http.close();
    jdbc.execute("TRUNCATE email_messages");
    fixtures.truncate();
  }

  // ==================== DELIVERY OF THE LINK ====================

  @Test
  void givenOwnerInvites_whenLoopRuns_thenOnlyTheInviteeReceivesTheLinkAndAcceptsWithIt()
      throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser invitee = fixtures.user("invitee");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));

    // When
    HttpResponse<String> created = invite(owner, organization, invitee.email(), "developer");
    JsonNode queued = listed(owner, organization).getFirst();
    job.tick();
    JsonNode sent = listed(owner, organization).getFirst();

    // Then: the response carries no link and no token; the email does, on the dashboard's origin
    OpenApiContract.expect(created, 201);
    assertThat(mapper.readTree(created.body()).has("acceptUrl")).isFalse();
    assertThat(created.body()).doesNotContain("#token=", "hri_");
    assertThat(queued.path("delivery").path("status").asString()).isEqualTo("QUEUED");
    assertThat(sent.path("delivery").path("status").asString()).isEqualTo("SENT");
    assertThat(sent.path("delivery").path("updatedAt").asString())
        .isEqualTo(clock.instant().toString());
    assertThat(RESEND.mailbox()).hasSize(1);
    JsonNode mail = delivered(0);
    assertThat(mail.path("to").get(0).asString()).isEqualTo(invitee.email());
    assertThat(mail.path("subject").asString()).isEqualTo("HookRelay: You're invited to join Acme");
    assertThat(mail.path("text").asString())
        .contains(owner.email() + " invited you to join Acme on HookRelay with the developer role.")
        .contains(DASHBOARD + "/invitations/accept#token=hri_");
    String token = InvitationMailbox.tokenIn(mail.path("text").asString());
    assertThat(mail.path("html").asString())
        .contains(DASHBOARD + "/invitations/accept#token=" + token);

    // When: the invitee follows the link
    HttpResponse<String> accepted = accept(invitee, token);

    // Then: a member, and the waiting reminder is cancelled with the acceptance (Section 8.4)
    OpenApiContract.expect(accepted, 200);
    assertThat(fixtures.role(organization, invitee.id())).isEqualTo("developer");
    UUID invitationId = invitationId(created);
    assertThat(message(invitationId, "INVITATION_REMINDER"))
        .containsEntry("state", "CANCELLED")
        .containsEntry("cancel_reason", "INVITATION_CLOSED")
        .containsEntry("content_ciphertext", null)
        .containsEntry("subject_fingerprint", null);
  }

  // ==================== ADDRESS AND INVITER SHAPES (features review M1) ====================

  @ParameterizedTest
  @ValueSource(
      strings = {"a,b@example.com", "x<y@example.com", "\"q\"@example.com", "a:b@example.com"})
  void givenAddressWithHeaderCharacters_whenInvited_then400AndNothingStored(String address)
      throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));

    // When
    HttpResponse<String> response = invite(owner, organization, address, "developer");

    // Then: refused at the boundary (not a 500 from the envelope), without echoing the value
    OpenApiContract.expect(response, 400);
    assertThat(mapper.readTree(response.body()).path("detail").asString())
        .isEqualTo(InvitationRequest.EMAIL_DETAIL);
    assertThat(response.body()).doesNotContain(address);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM organization_invitations", Long.class))
        .isZero();
    assertThat(jdbc.queryForObject("SELECT count(*) FROM email_messages", Long.class)).isZero();
  }

  @Test
  void givenInviterWithUnusualStoredAddress_whenInvited_thenCreatedAndInviterShownAsText()
      throws Exception {
    // Given: the creator's stored address has characters an address header may not carry
    ConsoleUser owner = fixtures.user("owner(ops)");
    ConsoleUser invitee = fixtures.user("invitee");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));

    // When
    HttpResponse<String> created = invite(owner, organization, invitee.email(), "developer");
    job.tick();

    // Then: the invitation is created and its email names the inviter as plain text
    OpenApiContract.expect(created, 201);
    assertThat(RESEND.mailbox()).hasSize(1);
    assertThat(delivered(0).path("text").asString())
        .contains(owner.email() + " invited you to join Acme");
    assertThat(delivered(0).path("html").asString()).contains("owner(ops)-");
  }

  @Test
  void givenOpenInvitation_whenThreeDaysPass_thenReminderCarriesTheSameLink() throws Exception {
    // Given: an invitation of 7 days, its email sent
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser invitee = fixtures.user("invitee");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    OpenApiContract.expect(invite(owner, organization, invitee.email(), "viewer"), 201);
    job.tick();
    String token = InvitationMailbox.tokenIn(delivered(0).path("text").asString());

    // When: a second before the reminder is due, then when it is
    clock.advance(REMINDER_AFTER.minusSeconds(1));
    job.tick();
    int beforeDue = RESEND.mailbox().size();
    clock.advance(Duration.ofSeconds(1));
    job.tick();

    // Then: one reminder, with the same token, after exactly 72 hours
    assertThat(beforeDue).isOne();
    assertThat(RESEND.mailbox()).hasSize(2);
    JsonNode reminder = delivered(1);
    assertThat(reminder.path("subject").asString())
        .startsWith("HookRelay: Reminder: your invitation to Acme expires on ");
    assertThat(InvitationMailbox.tokenIn(reminder.path("text").asString())).isEqualTo(token);
    OpenApiContract.expect(accept(invitee, token), 200);
  }

  // ==================== CANCELLATION (SECTION 8.4, R7) ====================

  @Test
  void givenRevokedBeforeTheLoopRuns_whenLoopRuns_thenNothingSentAndContentWiped()
      throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    HttpResponse<String> created = invite(owner, organization, "someone@example.com", "viewer");
    UUID invitationId = invitationId(created);

    // When
    OpenApiContract.expect(revoke(owner, organization, invitationId), 204);
    job.tick();
    clock.advance(REMINDER_AFTER);
    job.tick();

    // Then
    assertThat(RESEND.requests()).isEmpty();
    for (String kind : List.of("INVITATION", "INVITATION_REMINDER")) {
      assertThat(message(invitationId, kind))
          .containsEntry("state", "CANCELLED")
          .containsEntry("cancel_reason", "INVITATION_CLOSED")
          .containsEntry("content_ciphertext", null);
    }
  }

  @Test
  void givenReinvite_whenLoopRuns_thenOnlyTheNewLinkIsSentAndTheOldOneAnswers404()
      throws Exception {
    // Given: an invitation whose email has not gone out yet
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser invitee = fixtures.user("invitee");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    HttpResponse<String> first = invite(owner, organization, invitee.email(), "viewer");
    String oldToken = new InvitationMailbox(jdbc, cipher).token(invitationId(first));

    // When: the dashboard's Resend, which is the same create
    HttpResponse<String> second = invite(owner, organization, invitee.email(), "viewer");
    job.tick();

    // Then: the replaced invitation's emails are cancelled; only the new link goes out
    OpenApiContract.expect(second, 201);
    assertThat(message(invitationId(first), "INVITATION"))
        .containsEntry("state", "CANCELLED")
        .containsEntry("cancel_reason", "TOKEN_REPLACED");
    assertThat(message(invitationId(first), "INVITATION_REMINDER"))
        .containsEntry("cancel_reason", "TOKEN_REPLACED");
    assertThat(RESEND.mailbox()).hasSize(1);
    String newToken = InvitationMailbox.tokenIn(delivered(0).path("text").asString());
    assertThat(newToken).isNotEqualTo(oldToken);
    OpenApiContract.expect(accept(invitee, oldToken), 404);
    OpenApiContract.expect(accept(invitee, newToken), 200);
  }

  /** The paths of Section 8.4 that end an admin creator's invitations (features review M3). */
  enum CreatorPath {
    REMOVED,
    ROLE_LOWERED,
    LEFT,
    ORGANIZATION_DEACTIVATED,
    ACCOUNT_DELETED
  }

  @ParameterizedTest
  @EnumSource(CreatorPath.class)
  void givenCreatorsOpenInvitation_whenPathEndsIt_thenWaitingMailsCancelledAndWipedInTheSameCommit(
      CreatorPath path) throws Exception {
    // Given: an admin's open invitation, its invitation email and reminder waiting
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = fixtures.user("admin");
    UUID organization = fixtures.organization("Acme", members(owner, "owner", admin, "admin"));
    UUID invitation = invitationId(invite(admin, organization, "invitee@example.com", "developer"));

    // When
    switch (path) {
      case REMOVED ->
          OpenApiContract.expect(
              http.delete(membersPath(organization, admin), fixtures.token(owner)), 204);
      case ROLE_LOWERED ->
          OpenApiContract.expect(
              http.send(
                  "PATCH",
                  membersPath(organization, admin),
                  fixtures.token(owner),
                  "{\"role\": \"viewer\"}"),
              200);
      case LEFT ->
          OpenApiContract.expect(
              http.delete(membersPath(organization, admin), fixtures.token(admin)), 204);
      case ORGANIZATION_DEACTIVATED ->
          OpenApiContract.expect(
              http.send(
                  "POST",
                  "/v1/console/organizations/" + organization + "/deactivate",
                  fixtures.token(owner),
                  "{\"confirmName\": \"Acme\"}"),
              200);
      case ACCOUNT_DELETED -> {
        List<UUID> blocking =
            transactions.execute(status -> offboarding.lockAndRemoveMemberships(admin.id(), null));
        assertThat(blocking).isEmpty();
      }
    }

    // Then: both mails cancelled in that commit, content and token hash wiped; the invitee gets
    // nothing (the members' security notices of the path are sent)
    String reason =
        path == CreatorPath.ORGANIZATION_DEACTIVATED
            ? "ORGANIZATION_DEACTIVATED"
            : "INVITATION_CLOSED";
    for (String kind : List.of("INVITATION", "INVITATION_REMINDER")) {
      assertThat(message(invitation, kind))
          .containsEntry("state", "CANCELLED")
          .containsEntry("cancel_reason", reason)
          .containsEntry("content_ciphertext", null)
          .containsEntry("subject_fingerprint", null);
    }
    job.tick();
    for (int index = 0; index < RESEND.mailbox().size(); index++) {
      assertThat(delivered(index).path("to").get(0).asString()).isNotEqualTo("invitee@example.com");
    }
  }

  @Test
  void givenOperatorRevokesWithSql_whenLoopRuns_thenSendTimeCheckCancels() throws Exception {
    // Given: a change no transactional cancellation saw
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID invitationId = invitationId(invite(owner, organization, "someone@example.com", "viewer"));
    fixtures.revokeInvitation(invitationId, owner.id());

    // When
    job.tick();

    // Then
    assertThat(RESEND.requests()).isEmpty();
    assertThat(message(invitationId, "INVITATION"))
        .containsEntry("state", "CANCELLED")
        .containsEntry("cancel_reason", "INVITATION_CLOSED")
        .containsEntry("content_ciphertext", null);
  }

  @Test
  void givenOperatorReplacesTokenWithSql_whenLoopRuns_thenCancelledAsReplacedAndShownNotSent()
      throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID invitationId = invitationId(invite(owner, organization, "someone@example.com", "viewer"));
    jdbc.update(
        "UPDATE organization_invitations SET token_hash = ? WHERE id = ?",
        ConsoleFixtures.tokenHash(ConsoleFixtures.newToken()),
        invitationId);

    // When
    job.tick();

    // Then
    assertThat(RESEND.requests()).isEmpty();
    assertThat(message(invitationId, "INVITATION"))
        .containsEntry("cancel_reason", "TOKEN_REPLACED");
    JsonNode delivery = listed(owner, organization).getFirst().path("delivery");
    assertThat(delivery.path("status").asString()).isEqualTo("NOT_SENT");
    assertThat(delivery.path("updatedAt").asString()).isEqualTo(clock.instant().toString());
  }

  @Test
  void givenOrganizationDeactivatedWithSql_whenLoopRuns_thenSendTimeCheckCancels()
      throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID invitationId = invitationId(invite(owner, organization, "someone@example.com", "viewer"));
    fixtures.deactivate(organization);

    // When
    job.tick();

    // Then
    assertThat(RESEND.requests()).isEmpty();
    assertThat(message(invitationId, "INVITATION"))
        .containsEntry("cancel_reason", "INVITATION_CLOSED");
  }

  // ==================== RECIPIENT CAPS (SECTION 15, R6) ====================

  @Test
  void givenAddressCapOfOneOrganization_whenInvitedAgain_thenLimitThenAdmittedOnceTheWindowSlides()
      throws Exception {
    // Given: limit - 1 invitation emails sent to the address from this organization
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    String address = "capped@example.com";
    for (int sent = 0; sent < PER_ORGANIZATION_ADDRESS - 1; sent++) {
      OpenApiContract.expect(invite(owner, organization, address, "viewer"), 201);
      job.tick();
    }

    // When: the email that reaches the limit, then the one above it
    HttpResponse<String> atLimit = invite(owner, organization, address, "viewer");
    job.tick();
    HttpResponse<String> aboveLimit = invite(owner, organization, address, "viewer");

    // Then: refused with the wait until the oldest counted email leaves the window; the open
    // invitation and its emails are untouched (the transaction rolled back)
    OpenApiContract.expect(atLimit, 201);
    OpenApiContract.expect(aboveLimit, 429);
    assertThat(retryAfter(aboveLimit)).isEqualTo(RECIPIENT_WINDOW.toSeconds());
    assertThat(RESEND.mailbox()).hasSize(PER_ORGANIZATION_ADDRESS);
    assertThat(fixtures.openInvitations(organization)).isOne();
    assertThat(message(invitationId(atLimit), "INVITATION")).containsEntry("state", "SENT");

    // When: the first email leaves the 24-hour window
    clock.advance(RECIPIENT_WINDOW.plusSeconds(1));
    HttpResponse<String> later = invite(owner, organization, address, "viewer");

    // Then
    OpenApiContract.expect(later, 201);
  }

  @Test
  void givenOneUnitLeftOfTheGlobalAddressCap_whenTwoOrganizationsInviteAtOnce_thenOneAdmitted()
      throws Exception {
    // Given: limit - 1 invitation emails to the address, and two more organizations ready
    // (features review L5: the address advisory lock serializes concurrent creations)
    String address = "contested@example.com";
    for (int index = 0; index < PER_ADDRESS - 1; index++) {
      OpenApiContract.expect(inviteFromNewOrganization(index, address), 201);
    }
    ConsoleUser first = fixtures.user("owner-a");
    ConsoleUser second = fixtures.user("owner-b");
    UUID firstOrganization = fixtures.organization("Org A", members(first, "owner"));
    UUID secondOrganization = fixtures.organization("Org B", members(second, "owner"));
    String firstToken = fixtures.token(first);
    String secondToken = fixtures.token(second);
    String body = "{\"email\": \"" + address + "\", \"role\": \"viewer\"}";
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    List<Integer> statuses;
    try {
      // When: both create at once
      Future<HttpResponse<String>> fromFirst =
          executor.submit(() -> {
            start.await();
            return http.send("POST", invitationsPath(firstOrganization), firstToken, body);
          });
      Future<HttpResponse<String>> fromSecond =
          executor.submit(() -> {
            start.await();
            return http.send("POST", invitationsPath(secondOrganization), secondToken, body);
          });
      start.countDown();
      statuses =
          List.of(
              fromFirst.get(60, TimeUnit.SECONDS).statusCode(),
              fromSecond.get(60, TimeUnit.SECONDS).statusCode());
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10));
    }

    // Then: exactly one is admitted; the address has exactly the cap's emails
    assertThat(statuses).containsExactlyInAnyOrder(201, 429);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM email_messages WHERE kind = 'INVITATION'"
                    + " AND recipient_address = ?",
                Long.class,
                address))
        .isEqualTo(PER_ADDRESS);
  }

  @Test
  void givenAddressCapAcrossOrganizations_whenEleventhOrganizationInvites_thenRateLimited()
      throws Exception {
    // Given: limit - 1 organizations invited the address and their emails went out
    String address = "popular@example.com";
    for (int index = 0; index < PER_ADDRESS - 1; index++) {
      inviteFromNewOrganization(index, address);
      job.tick();
    }

    // When: the tenth (the limit) and the eleventh organization
    HttpResponse<String> atLimit = inviteFromNewOrganization(PER_ADDRESS - 1, address);
    HttpResponse<String> aboveLimit = inviteFromNewOrganization(PER_ADDRESS, address);

    // Then: a still-due email counts as well as a sent one
    OpenApiContract.expect(atLimit, 201);
    OpenApiContract.expect(aboveLimit, 429);
    assertThat(retryAfter(aboveLimit)).isPositive();
    assertThat(RESEND.mailbox()).hasSize(PER_ADDRESS - 1);
  }

  @Test
  void givenReminderDueWhileTheAddressIsAtItsCap_whenLoopRuns_thenReminderCancelledAsLimited()
      throws Exception {
    // Given: an invitation whose email went out; an hour before its reminder, ten other
    // organizations invite the same address and their emails go out
    String address = "busy@example.com";
    UUID first = invitationId(inviteFromNewOrganization(0, address));
    job.tick();
    clock.advance(REMINDER_AFTER.minusHours(1));
    for (int index = 1; index <= PER_ADDRESS; index++) {
      OpenApiContract.expect(inviteFromNewOrganization(index, address), 201);
    }
    job.tick();
    int sentBefore = RESEND.mailbox().size();

    // When: the reminder is due
    clock.advance(Duration.ofHours(1));
    job.tick();

    // Then: reminders count against the caps (R6); it is not sent
    assertThat(sentBefore).isEqualTo(PER_ADDRESS + 1);
    assertThat(RESEND.mailbox()).hasSize(PER_ADDRESS + 1);
    assertThat(message(first, "INVITATION_REMINDER"))
        .containsEntry("state", "CANCELLED")
        .containsEntry("cancel_reason", "RECIPIENT_LIMIT")
        .containsEntry("content_ciphertext", null);
  }

  // ==================== DELIVERY STATUS (SECTION 10.1) ====================

  @Test
  void givenProviderRejectsTheEmail_whenListed_thenFailed() throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    OpenApiContract.expect(invite(owner, organization, "someone@example.com", "viewer"), 201);
    RESEND.script(Answer.error(422, "validation_error"));

    // When
    job.tick();
    JsonNode delivery = listed(owner, organization).getFirst().path("delivery");

    // Then
    assertThat(delivery.path("status").asString()).isEqualTo("FAILED");
    assertThat(delivery.path("updatedAt").asString()).isEqualTo(clock.instant().toString());
  }

  @Test
  void givenInvitationWithoutEmail_whenListed_thenNotSentWithoutTime() throws Exception {
    // Given: an invitation from before invitation emails (written by SQL, no message)
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    fixtures.invitation(organization, "older@example.com", "viewer", owner.id());

    // When
    JsonNode delivery = listed(owner, organization).getFirst().path("delivery");

    // Then
    assertThat(delivery.path("status").asString()).isEqualTo("NOT_SENT");
    assertThat(delivery.path("updatedAt").isNull()).isTrue();
  }

  @Test
  void givenMessageOfAnotherOrganization_whenListed_thenItsStateIsNotShown() throws Exception {
    // Given: the invitation's message is moved to another organization (the read is scoped by
    // the authorized organization, review M7)
    ConsoleUser owner = fixtures.user("owner");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    UUID other = fixtures.organization("Other", members(fixtures.user("other"), "owner"));
    UUID invitationId = invitationId(invite(owner, organization, "someone@example.com", "viewer"));
    jdbc.update(
        "UPDATE email_messages SET organization_id = ? WHERE subject_id = ?", other, invitationId);

    // When
    JsonNode delivery = listed(owner, organization).getFirst().path("delivery");

    // Then
    assertThat(delivery.path("status").asString()).isEqualTo("NOT_SENT");
  }

  // ==================== LOG HYGIENE ====================

  @Test
  void givenInvitationFlow_whenLogsCaptured_thenNoTokenLinkOrAddress(CapturedOutput output)
      throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser invitee = fixtures.user("invitee");
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));

    // When: create, send, remind, accept
    OpenApiContract.expect(invite(owner, organization, invitee.email(), "viewer"), 201);
    job.tick();
    String token = InvitationMailbox.tokenIn(delivered(0).path("text").asString());
    clock.advance(REMINDER_AFTER);
    job.tick();
    OpenApiContract.expect(accept(invitee, token), 200);

    // Then
    assertThat(RESEND.mailbox()).hasSize(2);
    assertThat(output.getAll())
        .doesNotContain(token)
        .doesNotContain(token.substring(4))
        .doesNotContain(ConsoleFixtures.tokenHash(token))
        .doesNotContain("#token=")
        .doesNotContain(invitee.email())
        .doesNotContain(API_KEY);
  }

  // ==================== HELPERS ====================

  private HttpResponse<String> inviteFromNewOrganization(int index, String address)
      throws Exception {
    ConsoleUser owner = fixtures.user("owner-" + index);
    UUID organization = fixtures.organization("Org " + index, members(owner, "owner"));
    return invite(owner, organization, address, "viewer");
  }

  private HttpResponse<String> invite(
      ConsoleUser caller, UUID organization, String email, String role) throws Exception {
    ObjectNode body = mapper.createObjectNode();
    body.put("email", email);
    body.put("role", role);
    return http.send(
        "POST",
        invitationsPath(organization),
        fixtures.token(caller),
        mapper.writeValueAsString(body));
  }

  private List<JsonNode> listed(ConsoleUser caller, UUID organization) throws Exception {
    HttpResponse<String> response = http.get(invitationsPath(organization), fixtures.token(caller));
    OpenApiContract.expect(response, 200);
    List<JsonNode> items =
        mapper.readTree(response.body()).path("invitations").valueStream().toList();
    assertThat(items).isNotEmpty();
    return items;
  }

  private HttpResponse<String> revoke(ConsoleUser caller, UUID organization, UUID invitation)
      throws Exception {
    return http.delete(invitationsPath(organization) + "/" + invitation, fixtures.token(caller));
  }

  private HttpResponse<String> accept(ConsoleUser user, String token) throws Exception {
    return http.send("POST", ACCEPT, fixtures.token(user), "{\"token\": \"" + token + "\"}");
  }

  private static String membersPath(UUID organization, ConsoleUser member) {
    return "/v1/console/organizations/" + organization + "/members/" + member.id();
  }

  private static String invitationsPath(UUID organization) {
    return "/v1/console/organizations/" + organization + "/invitations";
  }

  private UUID invitationId(HttpResponse<String> created) {
    OpenApiContract.expect(created, 201);
    return UUID.fromString(
        mapper.readTree(created.body()).path("invitation").path("id").asString());
  }

  /** The {@code index}th request body the fake delivered, as JSON. */
  private JsonNode delivered(int index) {
    return mapper.readTree(RESEND.mailbox().get(index).body());
  }

  /** The invitation's newest message of {@code kind}. */
  private Map<String, Object> message(UUID invitationId, String kind) {
    return jdbc.queryForMap(
        "SELECT state, last_error_code AS cancel_reason, content_ciphertext, subject_fingerprint FROM email_messages"
            + " WHERE subject_type = 'INVITATION' AND subject_id = ? AND kind = ?"
            + " ORDER BY created_at DESC LIMIT 1",
        invitationId,
        kind);
  }

  private static long retryAfter(HttpResponse<String> response) {
    return Long.parseLong(response.headers().firstValue("Retry-After").orElseThrow());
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
