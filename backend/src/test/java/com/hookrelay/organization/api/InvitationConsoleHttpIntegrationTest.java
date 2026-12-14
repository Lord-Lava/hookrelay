package com.hookrelay.organization.api;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.security.EmailContentCipher;
import com.hookrelay.testsupport.OpenApiContract;
import com.hookrelay.testsupport.concurrency.BoundedShutdown;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.console.ConsoleFixtures;
import com.hookrelay.testsupport.console.ConsoleFixtures.ConsoleUser;
import com.hookrelay.testsupport.console.ConsoleFixtures.StoredInvitation;
import com.hookrelay.testsupport.console.ConsoleHttp;
import com.hookrelay.testsupport.email.EmailContexts;
import com.hookrelay.testsupport.email.InvitationMailbox;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.time.Poll;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Invitations over real HTTP ({@code docs/AUTH_PLAN.md} step A.4, H, I and J): the application on a
 * random port with the console enabled against {@link TestOidcProvider}, real PostgreSQL. Creation
 * with the rank rule on the new and on a replaced invitation's role, the pending limit counted
 * after a replacement, the address advisory lock against an account deletion in progress,
 * revocation, and acceptance under the user, organization and invitation locks with one 404 for
 * every invalid state. Tokens and their hashes are made and checked independently of the production
 * code ({@link ConsoleFixtures}); since {@code docs/EMAIL_PLAN.md} E3 the token appears in no
 * response and is read from the stored invitation email ({@link InvitationMailbox}). The membership
 * limit per user is {@value #MEMBERSHIP_LIMIT} here, so it is reachable in a test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class InvitationConsoleHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final int MEMBERSHIP_LIMIT = 3;
  private static final int PENDING_LIMIT = 50;
  private static final String ACCEPT = "/v1/console/invitations/accept";
  private static final String DASHBOARD = "https://app.example.com";
  private static final String INVALID = "urn:hookrelay:problem:invitation-invalid";
  private static final Duration LOCK_WAIT = Duration.ofSeconds(10);

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    registry.add("hookrelay.console.memberships.max-per-user", () -> MEMBERSHIP_LIMIT);
    // A trailing slash, which the binding removes.
    registry.add("hookrelay.console.dashboard-base-url", () -> DASHBOARD + "/");
    // Invitations reach the invitee by email only (docs/EMAIL_PLAN.md E3): the token is read from
    // the stored email
    EmailContexts.enableCapture(registry);
  }

  @AfterAll
  static void stopProvider() {
    OIDC.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private DataSource dataSource;
  @Autowired private EmailContentCipher emailCipher;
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
    fixtures.truncate();
  }

  // ==================== CREATE AND ACCEPT ====================

  @Test
  void givenOwner_whenInviteAndInviteeAccepts_thenMembershipWithInvitedRole() throws Exception {
    // Given: an owner and a person who is not a member; the address is sent in upper case
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");

    // When
    HttpResponse<String> created =
        invite(
            team.owner(),
            team.organization(),
            invitee.email().toUpperCase(Locale.ROOT),
            "developer");

    // Then: 201 with the normalized address, the creator, and the accept link with the token in
    // its fragment; only the token's SHA-256 is stored, and it expires seven days after creation
    OpenApiContract.expect(created, 201);
    JsonNode body = mapper.readTree(created.body());
    JsonNode invitation = body.path("invitation");
    UUID invitationId = UUID.fromString(invitation.path("id").asString());
    assertThat(invitation.path("email").asString()).isEqualTo(invitee.email());
    assertThat(invitation.path("role").asString()).isEqualTo("developer");
    assertThat(invitation.path("status").asString()).isEqualTo("PENDING");
    assertThat(invitation.path("createdBy").path("userId").asString())
        .isEqualTo(team.owner().id().toString());
    assertThat(invitation.path("createdBy").path("email").asString())
        .isEqualTo(team.owner().email());
    // the response holds no link and no token (docs/EMAIL_PLAN.md D-E05); the invitee's email does
    assertThat(body.has("acceptUrl")).isFalse();
    assertThat(created.body()).doesNotContain("hri_").doesNotContain("#token=");
    assertThat(invitation.path("delivery").path("status").asString()).isEqualTo("QUEUED");
    String token = tokenOf(created);
    assertThat(
            new InvitationMailbox(jdbc, emailCipher)
                .envelope(invitationId, "INVITATION")
                .path("text")
                .asString())
        .contains("https://app.example.com/invitations/accept#token=" + token);
    Map<String, Object> row = fixtures.invitationRow(invitationId);
    assertThat(row.get("token_hash")).isEqualTo(ConsoleFixtures.tokenHash(token));
    assertThat(row.get("email_normalized")).isEqualTo(invitee.email());
    assertThat(
            jdbc.queryForObject(
                "SELECT expires_at - created_at = interval '7 days' FROM organization_invitations"
                    + " WHERE id = ?",
                Boolean.class,
                invitationId))
        .isTrue();

    // When: the invitee accepts
    HttpResponse<String> accepted = accept(invitee, token);

    // Then: a membership with the invited role, created by the inviter; the invitation is used
    OpenApiContract.expect(accepted, 200);
    JsonNode result = mapper.readTree(accepted.body());
    assertThat(result.path("organizationId").asString()).isEqualTo(team.organization().toString());
    assertThat(result.path("organizationName").asString()).isEqualTo("Acme");
    assertThat(result.path("role").asString()).isEqualTo("developer");
    assertThat(fixtures.role(team.organization(), invitee.id())).isEqualTo("developer");
    assertThat(
            jdbc.queryForObject(
                "SELECT created_by_user_id FROM organization_memberships"
                    + " WHERE organization_id = ? AND user_id = ?",
                UUID.class,
                team.organization(),
                invitee.id()))
        .isEqualTo(team.owner().id());
    Map<String, Object> used = fixtures.invitationRow(invitationId);
    assertThat(used.get("accepted_by_user_id")).isEqualTo(invitee.id());
    assertThat(used.get("accepted_at")).isNotNull();
    assertThat(used.get("revoked_at")).isNull();

    // Then: the audit log, actors and roles only, never the address
    List<Map<String, Object>> audit = fixtures.auditRows(team.organization());
    assertThat(audit).hasSize(3);
    assertThat(audit.getFirst().get("action")).isEqualTo("INVITATION_CREATED");
    assertThat(audit.getFirst().get("actor_user_id")).isEqualTo(team.owner().id());
    assertThat(audit.getFirst().get("target_id")).isEqualTo(invitationId);
    assertThat(audit.getFirst().get("details").toString()).isEqualTo("{\"role\": \"developer\"}");
    assertThat(audit.subList(1, 3))
        .extracting(rowOf -> rowOf.get("action"))
        .containsExactlyInAnyOrder("INVITATION_ACCEPTED", "MEMBERSHIP_ADDED");
    assertThat(audit.subList(1, 3))
        .allSatisfy(rowOf -> {
          assertThat(rowOf.get("actor_user_id")).isEqualTo(invitee.id());
          assertThat(rowOf.get("details").toString()).isEqualTo("{\"role\": \"developer\"}");
        });
    assertThat(audit).allSatisfy(rowOf -> assertThat(rowOf.toString()).doesNotContain("invitee-"));
  }

  @Test
  void givenAdmin_whenInviteOwner_then403InsufficientRole() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response =
        invite(team.admin(), team.organization(), "newcomer@example.com", "owner");

    // Then: an admin grants only developer and viewer; nothing written
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "ConsoleForbidden");
    assertThat(fixtures.openInvitations(team.organization())).isZero();
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenAdmin_whenInviteDeveloper_then201() throws Exception {
    // Given
    Team team = team();

    // When
    HttpResponse<String> response =
        invite(team.admin(), team.organization(), "newcomer@example.com", "developer");

    // Then: one open invitation and one audit row with the admin as actor
    OpenApiContract.expect(response, 201);
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(1);
    List<Map<String, Object>> audit = fixtures.auditRows(team.organization());
    assertThat(audit).hasSize(1);
    assertThat(audit.getFirst().get("action")).isEqualTo("INVITATION_CREATED");
    assertThat(audit.getFirst().get("actor_user_id")).isEqualTo(team.admin().id());
  }

  @Test
  void givenExistingMember_whenInvited_then409AlreadyMember() throws Exception {
    // Given: the developer is a member; the address is sent with other letter case
    Team team = team();

    // When
    HttpResponse<String> response =
        invite(
            team.owner(),
            team.organization(),
            " " + team.developer().email().toUpperCase(Locale.ROOT) + " ",
            "viewer");

    // Then
    OpenApiContract.expect(response, 409);
    OpenApiContract.expectExample(response, "AlreadyMember");
    assertThat(fixtures.openInvitations(team.organization())).isZero();
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenOpenInvitation_whenReinvited_thenOldRevokedAndNewIssued() throws Exception {
    // Given: an open invitation of the address as viewer
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    HttpResponse<String> first =
        invite(team.owner(), team.organization(), invitee.email(), "viewer");
    UUID firstId = invitationId(first);
    String firstToken = tokenOf(first);

    // When: invited again, as developer
    HttpResponse<String> second =
        invite(team.owner(), team.organization(), invitee.email(), "developer");

    // Then: the old invitation is revoked by the owner and a new one issued; only one is open
    OpenApiContract.expect(second, 201);
    UUID secondId = invitationId(second);
    assertThat(secondId).isNotEqualTo(firstId);
    Map<String, Object> old = fixtures.invitationRow(firstId);
    assertThat(old.get("revoked_at")).isNotNull();
    assertThat(old.get("revoked_by_user_id")).isEqualTo(team.owner().id());
    assertThat(fixtures.invitationRow(secondId).get("role")).isEqualTo("developer");
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(1);
    // (rows of one transaction share created_at, so the replacement's two rows have no order)
    List<String> audit =
        fixtures.auditRows(team.organization()).stream()
            .map(row -> row.get("action") + " " + row.get("details"))
            .toList();
    assertThat(audit).hasSize(3).first().isEqualTo("INVITATION_CREATED {\"role\": \"viewer\"}");
    assertThat(audit.subList(1, 3))
        .containsExactlyInAnyOrder(
            "INVITATION_REVOKED {\"role\": \"viewer\", \"reason\": \"replaced\"}",
            "INVITATION_CREATED {\"role\": \"developer\"}");

    // Then: the old token is invalid, the new one grants developer
    assertInvalid(accept(invitee, firstToken));
    HttpResponse<String> accepted = accept(invitee, tokenOf(second));
    OpenApiContract.expect(accepted, 200);
    assertThat(fixtures.role(team.organization(), invitee.id())).isEqualTo("developer");
  }

  @ParameterizedTest(name = "{0} invitation, {1}")
  @CsvSource({"owner, pending", "admin, pending", "owner, expired", "admin, expired"})
  void
      givenAdminAndOpenOwnerOrAdminInvitation_whenReinvitedAsViewer_then403AndOldInvitationUnchanged(
          String role, String state) throws Exception {
    // Given: an owner's open invitation of a privileged role, pending or expired but not revoked
    Team team = team();
    String email = "privileged@example.com";
    StoredInvitation existing =
        "expired".equals(state)
            ? fixtures.expiredInvitation(team.organization(), email, role, team.owner().id())
            : fixtures.invitation(team.organization(), email, role, team.owner().id());
    Map<String, Object> before = fixtures.invitationRow(existing.id());

    // When: an admin replaces it with a viewer invitation
    HttpResponse<String> response = invite(team.admin(), team.organization(), email, "viewer");

    // Then: the admin may not revoke an owner's or admin's invitation, so nothing changes
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "ConsoleForbidden");
    assertThat(fixtures.invitationRow(existing.id())).isEqualTo(before);
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(1);
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  // ==================== REVOKE ====================

  @Test
  void givenOwner_whenRevokeInvitation_then204AndAuditRow() throws Exception {
    // Given
    Team team = team();
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), "x@example.com", "developer", team.admin().id());

    // When
    HttpResponse<String> response = revoke(team.owner(), team.organization(), invitation.id());

    // Then: revoked by the owner, one audit row; a second revocation is a 404
    OpenApiContract.expect(response, 204);
    Map<String, Object> row = fixtures.invitationRow(invitation.id());
    assertThat(row.get("revoked_at")).isNotNull();
    assertThat(row.get("revoked_by_user_id")).isEqualTo(team.owner().id());
    List<Map<String, Object>> audit = fixtures.auditRows(team.organization());
    assertThat(audit).hasSize(1);
    assertThat(audit.getFirst().get("action")).isEqualTo("INVITATION_REVOKED");
    assertThat(audit.getFirst().get("target_id")).isEqualTo(invitation.id());
    assertThat(audit.getFirst().get("details").toString()).isEqualTo("{\"role\": \"developer\"}");
    HttpResponse<String> again = revoke(team.owner(), team.organization(), invitation.id());
    OpenApiContract.expect(again, 404);
    assertThat(detail(again)).isEqualTo("Invitation not found");
  }

  @ParameterizedTest
  @ValueSource(strings = {"owner", "admin"})
  void givenAdminAndOwnerInvitation_whenRevoked_then403AndUnchanged(String role) throws Exception {
    // Given: an owner's invitation of a role the admin may not grant
    Team team = team();
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), "x@example.com", role, team.owner().id());
    Map<String, Object> before = fixtures.invitationRow(invitation.id());

    // When
    HttpResponse<String> response = revoke(team.admin(), team.organization(), invitation.id());

    // Then
    OpenApiContract.expect(response, 403);
    assertThat(type(response)).isEqualTo("urn:hookrelay:problem:insufficient-role");
    assertThat(fixtures.invitationRow(invitation.id())).isEqualTo(before);
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenInvitationOfOtherOrganization_whenRevoked_then404() throws Exception {
    // Given: the caller owns one organization; another organization has an invitation
    Team team = team();
    ConsoleUser foreignOwner = fixtures.user("foreign");
    UUID foreign = fixtures.organization("Foreign", members(foreignOwner, "owner"));
    StoredInvitation invitation =
        fixtures.invitation(foreign, "x@example.com", "viewer", foreignOwner.id());
    Map<String, Object> before = fixtures.invitationRow(invitation.id());

    // When: through the caller's own organization, and through the other organization
    HttpResponse<String> own = revoke(team.owner(), team.organization(), invitation.id());
    HttpResponse<String> other = revoke(team.owner(), foreign, invitation.id());

    // Then: 404 both ways, never a revocation
    OpenApiContract.expect(own, 404);
    assertThat(detail(own)).isEqualTo("Invitation not found");
    OpenApiContract.expect(other, 404);
    OpenApiContract.expectExample(other, "ConsoleNotFound");
    assertThat(fixtures.invitationRow(invitation.id())).isEqualTo(before);
    assertThat(fixtures.auditRows(foreign)).isEmpty();
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  // ==================== THE PENDING LIMIT ====================

  @Test
  void givenFiftyOpenInvitations_whenAnotherCreated_then409() throws Exception {
    // Given
    Team team = team();
    pendingInvitations(team, PENDING_LIMIT);

    // When
    HttpResponse<String> response =
        invite(team.owner(), team.organization(), "one-more@example.com", "viewer");

    // Then
    OpenApiContract.expect(response, 409);
    OpenApiContract.expectExample(response, "InvitationLimitReached");
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(PENDING_LIMIT);
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenFiftyPendingInvitations_whenAuthorizedReplacement_then201AndCountUnchanged()
      throws Exception {
    // Given: fifty pending invitations, one of them to the address that is invited again
    Team team = team();
    String email = "replaced@example.com";
    pendingInvitations(team, PENDING_LIMIT - 1);
    StoredInvitation existing =
        fixtures.invitation(team.organization(), email, "viewer", team.owner().id());

    // When: an owner replaces it
    HttpResponse<String> response = invite(team.owner(), team.organization(), email, "developer");

    // Then: the revocation frees its place before the limit is counted
    OpenApiContract.expect(response, 201);
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(PENDING_LIMIT);
    assertThat(fixtures.invitationRow(existing.id()).get("revoked_at")).isNotNull();
    assertThat(fixtures.auditRows(team.organization()))
        .extracting(row -> row.get("action"))
        .containsExactlyInAnyOrder("INVITATION_REVOKED", "INVITATION_CREATED");
  }

  @Test
  void givenFiftyPendingAndExpiredInvitation_whenReplaced_then409AndOldRowUnchanged()
      throws Exception {
    // Given: fifty pending invitations and an expired, unrevoked one of the invited address
    Team team = team();
    String email = "expired@example.com";
    pendingInvitations(team, PENDING_LIMIT);
    StoredInvitation expired =
        fixtures.expiredInvitation(team.organization(), email, "viewer", team.owner().id());
    Map<String, Object> before = fixtures.invitationRow(expired.id());

    // When
    HttpResponse<String> response = invite(team.owner(), team.organization(), email, "viewer");

    // Then: the expired row did not count, so revoking it frees nothing; the revocation and its
    // audit row are rolled back
    OpenApiContract.expect(response, 409);
    assertThat(detail(response)).isEqualTo("Too many pending invitations");
    assertThat(fixtures.invitationRow(expired.id())).isEqualTo(before);
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(PENDING_LIMIT + 1);
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @Test
  void givenFiftyPendingAndPrivilegedInvitation_whenAdminReplaces_then403AndUnchanged()
      throws Exception {
    // Given: fifty pending invitations, one of them an admin invitation of the invited address
    Team team = team();
    String email = "privileged@example.com";
    pendingInvitations(team, PENDING_LIMIT - 1);
    StoredInvitation privileged =
        fixtures.invitation(team.organization(), email, "admin", team.owner().id());
    Map<String, Object> before = fixtures.invitationRow(privileged.id());

    // When
    HttpResponse<String> response = invite(team.admin(), team.organization(), email, "developer");

    // Then: the rank rule refuses the replacement before the limit is reached
    OpenApiContract.expect(response, 403);
    assertThat(type(response)).isEqualTo("urn:hookrelay:problem:insufficient-role");
    assertThat(fixtures.invitationRow(privileged.id())).isEqualTo(before);
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(PENDING_LIMIT);
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  // ==================== ADDRESSES OF ACCOUNTS BEING DELETED ====================

  @Test
  void
      givenVerifiedDeletionPendingUser_whenInvited_then409InvitationAddressUnavailableAndNoInvitation()
          throws Exception {
    // Given: a user whose verified address was confirmed by a deletion that is still pending
    Team team = team();
    ConsoleUser leaving = fixtures.user("leaving");
    fixtures.markDeletionPending(leaving, true);

    // When
    HttpResponse<String> response =
        invite(team.owner(), team.organization(), leaving.email(), "viewer");

    // Then: the generic 409, nothing written
    OpenApiContract.expect(response, 409);
    OpenApiContract.expectExample(response, "InvitationAddressUnavailable");
    assertThat(invitationsTo(leaving.email())).isZero();
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  @ParameterizedTest(name = "verified={0}, confirmed={1}")
  @CsvSource({"false, false", "true, false", "false, true"})
  void givenUnverifiedDeletionPendingUser_whenInvited_then201InvitationCreated(
      boolean verified, boolean confirmed) throws Exception {
    // Given: a pending deletion whose address is unverified, or not confirmed live
    Team team = team();
    ConsoleUser leaving = fixtures.user("leaving", verified);
    fixtures.markDeletionPending(leaving, confirmed);

    // When
    HttpResponse<String> response =
        invite(team.owner(), team.organization(), leaving.email(), "viewer");

    // Then: such an account does not block the address
    OpenApiContract.expect(response, 201);
    assertThat(invitationsTo(leaving.email())).isEqualTo(1);
  }

  @Test
  void givenDeletionFinalizedForAddress_whenInvited_then201() throws Exception {
    // Given: a verified account whose pending deletion blocks its address
    Team team = team();
    ConsoleUser leaving = fixtures.user("leaving");
    fixtures.markDeletionPending(leaving, true);
    HttpResponse<String> blocked =
        invite(team.owner(), team.organization(), leaving.email(), "viewer");
    OpenApiContract.expect(blocked, 409);

    // When: the deletion is finalized (DELETED, address cleared)
    fixtures.markDeleted(leaving);
    HttpResponse<String> response =
        invite(team.owner(), team.organization(), leaving.email(), "viewer");

    // Then: the address can be invited again
    OpenApiContract.expect(response, 201);
    assertThat(invitationsTo(leaving.email())).isEqualTo(1);
  }

  @Test
  void
      givenConcurrentInviteCreationDuringDeletionPending_whenSerializedOnAddressLock_thenWaitsAndRejects409()
          throws Exception {
    // Given: a verified user whose deletion holds the address lock (the SHA-256 key derived here
    // independently) and moves the user to DELETION_PENDING, not yet committed
    Team team = team();
    ConsoleUser leaving = fixtures.user("leaving");
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<HttpResponse<String>> invitation = null;
    try (Connection deletion = dataSource.getConnection()) {
      deletion.setAutoCommit(false);
      execute(deletion, "SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", leaving.id());
      execute(deletion, "SELECT pg_advisory_xact_lock(?)", addressKey(leaving.email()));
      execute(deletion, ConsoleFixtures.DELETION_PENDING_UPDATE, true, leaving.id());

      // When: the invitation is created meanwhile
      invitation =
          executor.submit(
              () -> invite(team.owner(), team.organization(), leaving.email(), "viewer"));

      // Then: it waits on the address lock, not on a row
      Poll.until(
          LOCK_WAIT, "invitation creation waits on the address lock", this::waitingOnAddress);
      assertThat(invitation.isDone()).isFalse();
      deletion.commit();
      HttpResponse<String> response = invitation.get(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS);

      // Then: after the lock it sees the committed DELETION_PENDING state
      OpenApiContract.expect(response, 409);
      assertThat(type(response)).isEqualTo("urn:hookrelay:problem:invitation-address-unavailable");
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), invitation);
    }
    assertThat(invitationsTo(leaving.email())).isZero();
    assertThat(fixtures.auditRows(team.organization())).isEmpty();
  }

  // ==================== THE CREATOR'S AUTHORITY ====================

  @Test
  void givenRemovedOwnersOwnerInvitation_whenAccepted_then404AndRevokedWithAuditRow()
      throws Exception {
    // Given: two owners; the second invites another address of theirs as owner
    Team team = team();
    ConsoleUser second = fixtures.user("second-owner");
    ConsoleUser alt = fixtures.user("alt");
    addMember(team.organization(), second, "owner");
    HttpResponse<String> created = invite(second, team.organization(), alt.email(), "owner");
    OpenApiContract.expect(created, 201);
    UUID invitationId = invitationId(created);
    String token = tokenOf(created);

    // When: the first owner removes the second, who then accepts with the other account
    OpenApiContract.expect(removeMember(team.owner(), team.organization(), second), 204);
    HttpResponse<String> accepted = accept(alt, token);

    // Then: the removal revoked the invitation, with an audit row of the remover; nothing granted
    assertInvalid(accepted);
    assertThat(fixtures.role(team.organization(), alt.id())).isNull();
    Map<String, Object> row = fixtures.invitationRow(invitationId);
    assertThat(row.get("revoked_at")).isNotNull();
    assertThat(row.get("revoked_by_user_id")).isEqualTo(team.owner().id());
    assertThat(revocationOf(team.organization(), invitationId))
        .containsEntry("actor_user_id", team.owner().id())
        .containsEntry("details", "{\"role\": \"owner\", \"reason\": \"creator-removed\"}");
  }

  @Test
  void givenLeavingAdminsInvitation_whenAccepted_then404AndRevoked() throws Exception {
    // Given: the admin invites a developer
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    HttpResponse<String> created =
        invite(team.admin(), team.organization(), invitee.email(), "developer");
    OpenApiContract.expect(created, 201);
    String token = tokenOf(created);

    // When: the admin leaves, then the invitee accepts
    OpenApiContract.expect(removeMember(team.admin(), team.organization(), team.admin()), 204);
    HttpResponse<String> accepted = accept(invitee, token);

    // Then
    assertInvalid(accepted);
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
    assertThat(revocationOf(team.organization(), invitationId(created)))
        .containsEntry("actor_user_id", team.admin().id())
        .containsEntry("details", "{\"role\": \"developer\", \"reason\": \"creator-removed\"}");
  }

  @Test
  void givenDemotedOwnersInvitations_whenAccepted_thenOnlyThoseTheNewRoleGrantsRemain()
      throws Exception {
    // Given: a second owner invites an owner and a developer
    Team team = team();
    ConsoleUser second = fixtures.user("second-owner");
    ConsoleUser ownerInvitee = fixtures.user("owner-invitee");
    ConsoleUser developerInvitee = fixtures.user("developer-invitee");
    addMember(team.organization(), second, "owner");
    HttpResponse<String> ownerInvitation =
        invite(second, team.organization(), ownerInvitee.email(), "owner");
    HttpResponse<String> developerInvitation =
        invite(second, team.organization(), developerInvitee.email(), "developer");
    OpenApiContract.expect(ownerInvitation, 201);
    OpenApiContract.expect(developerInvitation, 201);
    String ownerToken = tokenOf(ownerInvitation);
    String developerToken = tokenOf(developerInvitation);

    // When: the first owner lowers the second to admin, then both invitees accept
    OpenApiContract.expect(
        changeMemberRole(team.owner(), team.organization(), second, "admin"), 200);
    HttpResponse<String> asOwner = accept(ownerInvitee, ownerToken);
    HttpResponse<String> asDeveloper = accept(developerInvitee, developerToken);

    // Then: an admin may not grant owner, so that invitation was revoked; developer still holds
    assertInvalid(asOwner);
    assertThat(fixtures.role(team.organization(), ownerInvitee.id())).isNull();
    assertThat(revocationOf(team.organization(), invitationId(ownerInvitation)))
        .containsEntry("actor_user_id", team.owner().id())
        .containsEntry("details", "{\"role\": \"owner\", \"reason\": \"creator-role-lowered\"}");
    OpenApiContract.expect(asDeveloper, 200);
    assertThat(fixtures.role(team.organization(), developerInvitee.id())).isEqualTo("developer");
  }

  @Test
  void givenAdminLoweredToViewer_whenDeveloperInvitationAccepted_then404AndRevoked()
      throws Exception {
    // Given: the admin invites a developer
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    HttpResponse<String> created =
        invite(team.admin(), team.organization(), invitee.email(), "developer");
    OpenApiContract.expect(created, 201);
    String token = tokenOf(created);

    // When: the owner lowers the admin to viewer
    OpenApiContract.expect(
        changeMemberRole(team.owner(), team.organization(), team.admin(), "viewer"), 200);
    HttpResponse<String> accepted = accept(invitee, token);

    // Then: a viewer grants nothing, so the invitation no longer brings back developer rights
    assertInvalid(accepted);
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
    assertThat(fixtures.openInvitations(team.organization())).isZero();
  }

  @ParameterizedTest
  @CsvSource({
    "none, owner",
    "admin, owner",
    "admin, admin",
    "developer, developer",
    "viewer, viewer"
  })
  void givenCreatorWhoMayNoLongerGrantTheRole_whenAccepted_then404AndNoMembership(
      String creatorRole, String invitedRole) throws Exception {
    // Given: an invitation stored with SQL, whose creator was then removed or lowered by SQL too,
    // so only acceptance's own re-check of the creator stands between it and a membership
    Team team = team();
    ConsoleUser creator = fixtures.user("creator");
    ConsoleUser invitee = fixtures.user("invitee");
    addMember(team.organization(), creator, "owner");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), invitedRole, creator.id());
    if ("none".equals(creatorRole)) {
      jdbc.update(
          "DELETE FROM organization_memberships WHERE organization_id = ? AND user_id = ?",
          team.organization(),
          creator.id());
    } else {
      jdbc.update(
          "UPDATE organization_memberships SET role = ? WHERE organization_id = ? AND user_id = ?",
          creatorRole,
          team.organization(),
          creator.id());
    }

    // When
    HttpResponse<String> response = accept(invitee, invitation.token());

    // Then: the same 404 as every invalid state; the invitation stays as it was
    assertInvalid(response);
    assertThat(withoutTimestamp(response))
        .isEqualTo(withoutTimestamp(accept(invitee, ConsoleFixtures.newToken())));
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
    assertThat(fixtures.invitationRow(invitation.id()).get("accepted_at")).isNull();
  }

  @Test
  void givenAcceptedThenRemoved_whenAcceptedAgainBySameUser_then404AndNoMembership()
      throws Exception {
    // Given: the invitee accepted and was removed later
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "developer", team.owner().id());
    OpenApiContract.expect(accept(invitee, invitation.token()), 200);
    OpenApiContract.expect(removeMember(team.owner(), team.organization(), invitee), 204);

    // When: the token is replayed
    HttpResponse<String> again = accept(invitee, invitation.token());

    // Then: no role and no organization name reported, no membership
    assertInvalid(again);
    assertThat(again.body()).doesNotContain("Acme");
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
  }

  // ==================== INVALID ACCEPTANCES ====================

  @Test
  void givenExpiredInvitation_whenAccepted_then404InvitationInvalid() throws Exception {
    // Given
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    StoredInvitation expired =
        fixtures.expiredInvitation(
            team.organization(), invitee.email(), "developer", team.owner().id());

    // When
    HttpResponse<String> response = accept(invitee, expired.token());

    // Then
    assertInvalid(response);
    OpenApiContract.expectExample(response, "InvitationInvalid");
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
    assertThat(fixtures.invitationRow(expired.id()).get("accepted_at")).isNull();
  }

  @Test
  void givenRevokedInvitation_whenAccepted_then404InvitationInvalid() throws Exception {
    // Given: created and revoked through the API
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    HttpResponse<String> created =
        invite(team.owner(), team.organization(), invitee.email(), "developer");
    String token = tokenOf(created);
    OpenApiContract.expect(revoke(team.owner(), team.organization(), invitationId(created)), 204);

    // When
    HttpResponse<String> response = accept(invitee, token);

    // Then
    assertInvalid(response);
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
  }

  @Test
  void givenAcceptedInvitation_whenAcceptedByOtherUser_then404InvitationInvalid() throws Exception {
    // Given: accepted by the invitee
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    ConsoleUser other = fixtures.user("other");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "developer", team.owner().id());
    OpenApiContract.expect(accept(invitee, invitation.token()), 200);

    // When: the token is replayed by another user
    HttpResponse<String> response = accept(other, invitation.token());

    // Then: the same 404 as an unknown token, not an email mismatch
    assertInvalid(response);
    assertThat(fixtures.role(team.organization(), other.id())).isNull();
    assertThat(fixtures.invitationRow(invitation.id()).get("accepted_by_user_id"))
        .isEqualTo(invitee.id());
  }

  @Test
  void givenAcceptedInvitation_whenAcceptedAgainBySameUser_then200Idempotent() throws Exception {
    // Given
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "viewer", team.owner().id());
    HttpResponse<String> first = accept(invitee, invitation.token());

    // When
    HttpResponse<String> again = accept(invitee, invitation.token());

    // Then: the same answer, one membership, one acceptance in the audit log
    OpenApiContract.expect(first, 200);
    OpenApiContract.expect(again, 200);
    assertThat(mapper.readTree(again.body())).isEqualTo(mapper.readTree(first.body()));
    assertThat(fixtures.role(team.organization(), invitee.id())).isEqualTo("viewer");
    assertThat(fixtures.auditRows(team.organization()))
        .extracting(row -> row.get("action"))
        .containsExactlyInAnyOrder("INVITATION_ACCEPTED", "MEMBERSHIP_ADDED");
  }

  @Test
  void givenDifferentVerifiedEmail_whenAccepted_then403EmailMismatchAndInvitationStaysOpen()
      throws Exception {
    // Given: an invitation of the invitee's address
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    ConsoleUser other = fixtures.user("other");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "developer", team.owner().id());

    // When: another verified user holds the link
    HttpResponse<String> response = accept(other, invitation.token());

    // Then: 403 naming neither address; the invitation stays open for the invitee
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "InvitationEmailMismatch");
    assertThat(response.body()).doesNotContain(invitee.email()).doesNotContain(other.email());
    assertThat(fixtures.role(team.organization(), other.id())).isNull();
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(1);
    OpenApiContract.expect(accept(invitee, invitation.token()), 200);
  }

  @Test
  void givenUnverifiedEmail_whenAccepted_then403EmailNotVerified() throws Exception {
    // Given: the invited address, not verified yet
    Team team = team();
    ConsoleUser unverified = fixtures.user("unverified", false);
    StoredInvitation invitation =
        fixtures.invitation(
            team.organization(), unverified.email(), "developer", team.owner().id());

    // When
    HttpResponse<String> response = accept(unverified, invitation.token());

    // Then
    OpenApiContract.expect(response, 403);
    OpenApiContract.expectExample(response, "EmailNotVerified");
    assertThat(fixtures.role(team.organization(), unverified.id())).isNull();
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(1);
  }

  @Test
  void givenDeactivatedOrganization_whenAccepted_then404() throws Exception {
    // Given
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "developer", team.owner().id());
    fixtures.deactivate(team.organization());

    // When
    HttpResponse<String> response = accept(invitee, invitation.token());

    // Then
    assertInvalid(response);
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
    assertThat(fixtures.invitationRow(invitation.id()).get("accepted_at")).isNull();
  }

  @Test
  void givenEveryInvalidState_whenAccepted_thenIdentical404ApartFromTimestamp() throws Exception {
    // Given: an unknown token, and expired, revoked, someone else's and deactivated invitations
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    ConsoleUser first = fixtures.user("first");
    UUID owner = team.owner().id();
    String email = invitee.email();
    StoredInvitation expired =
        fixtures.expiredInvitation(team.organization(), email, "viewer", owner);
    StoredInvitation revoked =
        fixtures.invitation(team.organization(), first.email(), "viewer", owner);
    fixtures.revokeInvitation(revoked.id(), owner);
    StoredInvitation used =
        fixtures.invitation(team.organization(), "used@example.com", "viewer", owner);
    jdbc.update(
        "UPDATE organization_invitations SET accepted_at = now(), accepted_by_user_id = ?"
            + " WHERE id = ?",
        first.id(),
        used.id());
    ConsoleUser otherOwner = fixtures.user("owner2");
    UUID archived = fixtures.organization("Archived", members(otherOwner, "owner"));
    StoredInvitation deactivated = fixtures.invitation(archived, email, "viewer", otherOwner.id());
    fixtures.deactivate(archived);

    // When
    List<HttpResponse<String>> responses = new ArrayList<>();
    for (String token :
        List.of(
            ConsoleFixtures.newToken(),
            expired.token(),
            revoked.token(),
            used.token(),
            deactivated.token())) {
      responses.add(accept(invitee, token));
    }

    // Then: one body for all (apart from the timestamp), the documented example
    JsonNode expected = withoutTimestamp(responses.getFirst());
    for (HttpResponse<String> response : responses) {
      assertInvalid(response);
      OpenApiContract.expectExample(response, "InvitationInvalid");
      assertThat(withoutTimestamp(response)).isEqualTo(expected);
      assertThat(response.headers().allValues("Cache-Control")).containsExactly("no-store");
    }
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
    assertThat(fixtures.role(archived, invitee.id())).isNull();
  }

  @ParameterizedTest
  @MethodSource("malformedAcceptBodies")
  void givenMalformedToken_whenAccepted_then400AndNothingChanged(String body) throws Exception {
    // Given
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    fixtures.invitation(team.organization(), invitee.email(), "viewer", team.owner().id());
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response = http.send("POST", ACCEPT, fixtures.token(invitee), body);

    // Then
    OpenApiContract.expect(response, 400);
    assertThat(response.body()).doesNotContain("hri_");
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  static Stream<String> malformedAcceptBodies() {
    String valid = ConsoleFixtures.newToken();
    return Stream.of(
        "{}",
        "{\"token\": null}",
        "{\"token\": \"\"}",
        "{\"token\": \"hri_short\"}",
        "{\"token\": \"hrx_" + valid.substring(4) + "\"}",
        "{\"token\": \"" + valid + "A\"}",
        "{\"token\": \"" + valid.substring(0, valid.length() - 1) + "+\"}",
        "{\"token\": \" " + valid + "\"}",
        "not json");
  }

  @Test
  void givenMembershipLimitReached_whenAccepted_then409MembershipLimitReached() throws Exception {
    // Given: the invitee holds the most memberships allowed here
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    for (int index = 0; index < MEMBERSHIP_LIMIT; index++) {
      fixtures.organization("Other " + index, members(invitee, "viewer"));
    }
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "viewer", team.owner().id());

    // When
    HttpResponse<String> response = accept(invitee, invitation.token());

    // Then: the limit's 409; the invitation stays open
    OpenApiContract.expect(response, 409);
    assertThat(type(response)).isEqualTo("urn:hookrelay:problem:organization-limit-reached");
    assertThat(detail(response)).isEqualTo("Membership limit reached");
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(1);
  }

  @Test
  void givenMemberWithInvitation_whenAccepted_then409AlreadyMember() throws Exception {
    // Given: an invitation of a member's address, made before they joined
    Team team = team();
    StoredInvitation invitation =
        fixtures.invitation(
            team.organization(), team.developer().email(), "admin", team.owner().id());

    // When
    HttpResponse<String> response = accept(team.developer(), invitation.token());

    // Then: no second membership and no role change
    OpenApiContract.expect(response, 409);
    assertThat(type(response)).isEqualTo("urn:hookrelay:problem:already-member");
    assertThat(fixtures.role(team.organization(), team.developer().id())).isEqualTo("developer");
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(1);
  }

  // ==================== ACCEPTANCE UNDER THE USER ROW LOCK ====================

  @ParameterizedTest(name = "{0}, repeat={1}")
  @CsvSource({
    "DELETION_PENDING, false",
    "DELETED, false",
    "DELETION_PENDING, true",
    "DELETED, true"
  })
  void givenInactiveUserAlreadyAuthenticated_whenAcceptInvited_then401AndNoMembership(
      String status, boolean repeat) throws Exception {
    // Given: the invitee's requests pass the interceptor on the stored ACTIVE row (the same token
    // within 60 seconds is read without a write); for a repeat, the invitation was accepted
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "developer", team.owner().id());
    String access = fixtures.token(invitee);
    assertThat(http.get("/v1/console/me", access).statusCode()).isEqualTo(200);
    if (repeat) {
      OpenApiContract.expect(acceptWith(access, invitation.token()), 200);
    }
    Map<String, Object> invitationBefore = fixtures.invitationRow(invitation.id());
    int auditBefore = fixtures.auditRows(team.organization()).size();
    ExecutorService executor = Executors.newSingleThreadExecutor();
    Future<HttpResponse<String>> acceptance = null;
    try (Connection deletion = dataSource.getConnection()) {
      // Given: an account deletion locks the user row first, removes the memberships and moves
      // the user on, not yet committed
      deletion.setAutoCommit(false);
      execute(deletion, "SELECT id FROM users WHERE id = ? FOR NO KEY UPDATE", invitee.id());
      execute(deletion, "DELETE FROM organization_memberships WHERE user_id = ?", invitee.id());
      if ("DELETED".equals(status)) {
        execute(deletion, ConsoleFixtures.DELETED_UPDATE, invitee.id());
      } else {
        execute(deletion, ConsoleFixtures.DELETION_PENDING_UPDATE, true, invitee.id());
      }

      // When: the invitee accepts meanwhile
      acceptance = executor.submit(() -> acceptWith(access, invitation.token()));

      // Then: the acceptance waits on the user row; once the deletion commits, the locked row's
      // status decides
      Poll.until(LOCK_WAIT, "acceptance waits on the user row", this::waitingOnUserRow);
      deletion.commit();
      HttpResponse<String> response = acceptance.get(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS);
      OpenApiContract.expect(response, 401);
      OpenApiContract.expectExample(response, "ConsoleUnauthorized");
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), acceptance);
    }
    assertThat(fixtures.role(team.organization(), invitee.id())).isNull();
    assertThat(fixtures.invitationRow(invitation.id())).isEqualTo(invitationBefore);
    assertThat(fixtures.auditRows(team.organization())).hasSize(auditBefore);
  }

  @Test
  void givenConcurrentAcceptsBySameUser_whenAccepted_thenOneMembership() throws Exception {
    // Given
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    StoredInvitation invitation =
        fixtures.invitation(team.organization(), invitee.email(), "developer", team.owner().id());
    String access = fixtures.token(invitee);
    assertThat(http.get("/v1/console/me", access).statusCode()).isEqualTo(200);

    // When: six acceptances released together
    List<Integer> statuses =
        Races.race(6, () -> acceptWith(access, invitation.token()).statusCode());

    // Then: all succeed (one acceptance, the rest repeats), one membership, one audit pair
    assertThat(statuses).hasSize(6).containsOnly(200);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM organization_memberships WHERE user_id = ?",
                Integer.class,
                invitee.id()))
        .isEqualTo(1);
    assertThat(fixtures.auditRows(team.organization()))
        .extracting(row -> row.get("action"))
        .containsExactlyInAnyOrder("INVITATION_ACCEPTED", "MEMBERSHIP_ADDED");
  }

  // ==================== LIST ====================

  @Test
  void givenCreatedInvitation_whenListed_thenNoTokenInResponse() throws Exception {
    // Given: one created through the API, an expired one, and a revoked and an accepted one
    Team team = team();
    HttpResponse<String> created =
        invite(team.owner(), team.organization(), "pending@example.com", "developer");
    String token = tokenOf(created);
    UUID owner = team.owner().id();
    StoredInvitation expired =
        fixtures.expiredInvitation(team.organization(), "expired@example.com", "viewer", owner);
    StoredInvitation revoked =
        fixtures.invitation(team.organization(), "revoked@example.com", "viewer", owner);
    fixtures.revokeInvitation(revoked.id(), owner);
    ConsoleUser joined = fixtures.user("joined");
    StoredInvitation accepted =
        fixtures.invitation(team.organization(), joined.email(), "viewer", owner);
    OpenApiContract.expect(accept(joined, accepted.token()), 200);

    // When
    HttpResponse<String> response =
        http.get(invitationsPath(team.organization()), fixtures.token(team.admin()));

    // Then: the open invitations newest first, with their status; no token, hash or revoked row
    OpenApiContract.expect(response, 200);
    JsonNode page = mapper.readTree(response.body());
    JsonNode items = page.path("invitations");
    assertThat(items).hasSize(2);
    assertThat(items.get(0).path("id").asString()).isEqualTo(invitationId(created).toString());
    assertThat(items.get(0).path("status").asString()).isEqualTo("PENDING");
    assertThat(items.get(1).path("id").asString()).isEqualTo(expired.id().toString());
    assertThat(items.get(1).path("status").asString()).isEqualTo("EXPIRED");
    assertThat(page.path("nextCursor").isNull()).isTrue();
    assertThat(response.body())
        .doesNotContain(token)
        .doesNotContain(token.substring(4))
        .doesNotContain(ConsoleFixtures.tokenHash(token))
        .doesNotContain("revoked@example.com")
        .doesNotContain(joined.email())
        .doesNotContain("token");
  }

  @Test
  void givenInvitationsPage_whenCursorFollowed_thenEachOpenInvitationOnceNewestFirst()
      throws Exception {
    // Given: five open invitations a minute apart
    Team team = team();
    List<UUID> newestFirst = new ArrayList<>();
    for (int index = 0; index < 5; index++) {
      newestFirst.add(
          fixtures
              .invitation(
                  team.organization(),
                  "person-" + index + "@example.com",
                  "viewer",
                  team.owner().id(),
                  Duration.ofMinutes(index),
                  Duration.ofDays(7))
              .id());
    }

    // When: pages of two
    List<String> seen = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    do {
      String query = "?limit=2" + (cursor == null ? "" : "&cursor=" + cursor);
      HttpResponse<String> response =
          http.get(invitationsPath(team.organization()) + query, fixtures.token(team.owner()));
      OpenApiContract.expect(response, 200);
      JsonNode page = mapper.readTree(response.body());
      page.path("invitations").forEach(item -> seen.add(item.path("id").asString()));
      cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asString();
      pages++;
    } while (cursor != null && pages < 5);

    // Then
    assertThat(pages).isEqualTo(3);
    assertThat(seen).containsExactlyElementsOf(newestFirst.stream().map(UUID::toString).toList());
  }

  @Test
  void givenCursorOfOtherOrganization_whenListed_then400InvalidCursor() throws Exception {
    // Given: a cursor of the caller's other organization
    Team team = team();
    UUID other = fixtures.organization("Other", members(team.owner(), "owner"));
    for (int index = 0; index < 3; index++) {
      fixtures.invitation(other, "p" + index + "@example.com", "viewer", team.owner().id());
    }
    String token = fixtures.token(team.owner());
    String cursor =
        mapper
            .readTree(http.get(invitationsPath(other) + "?limit=1", token).body())
            .path("nextCursor")
            .asString();

    // When
    HttpResponse<String> response =
        http.get(invitationsPath(team.organization()) + "?cursor=" + cursor, token);
    HttpResponse<String> limit =
        http.get(invitationsPath(team.organization()) + "?limit=101", token);

    // Then
    OpenApiContract.expect(response, 400);
    assertThat(detail(response)).isEqualTo("Invalid cursor");
    OpenApiContract.expect(limit, 400);
  }

  // ==================== REQUEST VALIDATION AND EMAIL RULE ====================

  @ParameterizedTest
  @MethodSource("invalidInvitationBodies")
  void givenInvalidEmailOrRole_whenInvited_then400AndNothingWritten(String body) throws Exception {
    // Given
    Team team = team();
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response =
        http.send("POST", invitationsPath(team.organization()), fixtures.token(team.owner()), body);

    // Then
    OpenApiContract.expect(response, 400);
    assertThat(fixtures.rowCounts()).isEqualTo(before);
  }

  static Stream<String> invalidInvitationBodies() {
    return Stream.of(
        "{\"role\": \"viewer\"}",
        "{\"email\": \"x@\", \"role\": \"viewer\"}",
        "{\"email\": \"@x\", \"role\": \"viewer\"}",
        "{\"email\": \"no-at-sign\", \"role\": \"viewer\"}",
        "{\"email\": \"a@b@example.com\", \"role\": \"viewer\"}",
        "{\"email\": \"a b@example.com\", \"role\": \"viewer\"}",
        "{\"email\": \"a\\u0007b@example.com\", \"role\": \"viewer\"}",
        "{\"email\": \"j\\u00f6rg@example.com\", \"role\": \"viewer\"}",
        "{\"email\": \"" + "a".repeat(309) + "@example.com\", \"role\": \"viewer\"}",
        "{\"email\": \"ok@example.com\"}",
        "{\"email\": \"ok@example.com\", \"role\": \"Owner\"}",
        "{\"email\": \"ok@example.com\", \"role\": \"superuser\"}",
        "not json");
  }

  @Test
  void givenShortestAndLongestAddresses_whenInvited_then201() throws Exception {
    // Given: three characters, and 320
    Team team = team();
    String longest = "a".repeat(308) + "@example.com";
    assertThat(longest).hasSize(320);

    // When / Then
    for (String email : List.of("x@y", longest)) {
      OpenApiContract.expect(invite(team.owner(), team.organization(), email, "viewer"), 201);
    }
    assertThat(fixtures.openInvitations(team.organization())).isEqualTo(2);
  }

  @Test
  void givenUnverifiedEmail_whenCallingInvitationRoutes_then403EmailNotVerified() throws Exception {
    // Given: an owner whose email is not verified (yet)
    ConsoleUser owner = fixtures.user("owner", false);
    UUID organization = fixtures.organization("Acme", members(owner, "owner"));
    StoredInvitation invitation =
        fixtures.invitation(organization, "x@example.com", "viewer", owner.id());
    String token = fixtures.token(owner);
    String path = invitationsPath(organization);

    // When / Then: every invitation route answers the email problem, documented as the 403's
    // alternative
    for (HttpResponse<String> response :
        List.of(
            http.send("POST", path, token, "{\"email\": \"y@example.com\", \"role\": \"viewer\"}"),
            http.get(path, token),
            http.delete(path + "/" + invitation.id(), token))) {
      OpenApiContract.expect(response, 403);
      OpenApiContract.expectExample(response, "EmailNotVerified");
    }
    assertThat(fixtures.openInvitations(organization)).isEqualTo(1);
    assertThat(fixtures.auditRows(organization)).isEmpty();
  }

  // ==================== THE TOKEN ONLY IN THE CREATING RESPONSE ====================

  @Test
  void givenInvitationFlow_whenLogsCaptured_thenTokenAbsent(CapturedOutput output)
      throws Exception {
    // Given: two invitations created through the API
    Team team = team();
    ConsoleUser invitee = fixtures.user("invitee");
    ConsoleUser other = fixtures.user("other");
    HttpResponse<String> created =
        invite(team.owner(), team.organization(), invitee.email(), "developer");
    HttpResponse<String> revokedCreated =
        invite(team.owner(), team.organization(), "revoked@example.com", "viewer");
    String token = tokenOf(created);
    String revokedToken = tokenOf(revokedCreated);
    OpenApiContract.expect(created, 201);
    OpenApiContract.expect(revokedCreated, 201);

    // When: every other call of the flow, failures included
    String path = invitationsPath(team.organization());
    List<HttpResponse<String>> others = new ArrayList<>();
    others.add(http.get(path, fixtures.token(team.owner())));
    others.add(revoke(team.owner(), team.organization(), invitationId(revokedCreated)));
    others.add(accept(invitee, revokedToken));
    others.add(accept(other, token));
    others.add(
        http.send("POST", ACCEPT, fixtures.token(invitee), "{\"token\": \"" + token + "x\"}"));
    others.add(accept(invitee, token));
    others.add(accept(invitee, token));
    others.add(accept(other, token));
    others.add(
        http.get(
            "/v1/console/organizations/" + team.organization() + "/audit-events",
            fixtures.token(team.owner())));
    others.add(
        http.get(
            "/v1/console/organizations/" + team.organization() + "/members",
            fixtures.token(team.owner())));
    others.add(http.get("/v1/console/me", fixtures.token(invitee)));

    // Then: the calls answered as documented
    assertThat(others)
        .extracting(HttpResponse::statusCode)
        .containsExactly(200, 204, 404, 403, 400, 200, 200, 404, 200, 200, 200);

    // Then: neither token, its random part nor its hash is in any response, the creating ones
    // included (docs/EMAIL_PLAN.md D-E05), or in the log
    others.add(created);
    others.add(revokedCreated);
    List<String> secrets = new ArrayList<>();
    for (String value : List.of(token, revokedToken)) {
      secrets.add(value);
      secrets.add(value.substring(4));
      secrets.add(ConsoleFixtures.tokenHash(value));
    }
    for (HttpResponse<String> response : others) {
      for (String secret : secrets) {
        assertThat(response.body()).doesNotContain(secret);
        assertThat(response.headers().map().toString()).doesNotContain(secret);
      }
    }
    for (String secret : secrets) {
      assertThat(output.getAll()).doesNotContain(secret);
    }
  }

  // ==================== HELPERS ====================

  /** An organization with one member of each role. */
  private record Team(
      UUID organization,
      ConsoleUser owner,
      ConsoleUser admin,
      ConsoleUser developer,
      ConsoleUser viewer) {}

  private Team team() {
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = fixtures.user("admin");
    ConsoleUser developer = fixtures.user("developer");
    ConsoleUser viewer = fixtures.user("viewer");
    UUID organization =
        fixtures.organization(
            "Acme",
            members(owner, "owner", admin, "admin", developer, "developer", viewer, "viewer"));
    return new Team(organization, owner, admin, developer, viewer);
  }

  private void pendingInvitations(Team team, int count) {
    for (int index = 0; index < count; index++) {
      fixtures.invitation(
          team.organization(), "pending-" + index + "@example.com", "viewer", team.owner().id());
    }
  }

  private void addMember(UUID organization, ConsoleUser user, String role) {
    jdbc.update(
        "INSERT INTO organization_memberships (organization_id, user_id, role) VALUES (?, ?, ?)",
        organization,
        user.id(),
        role);
  }

  private static String memberPath(UUID organization, ConsoleUser member) {
    return "/v1/console/organizations/" + organization + "/members/" + member.id();
  }

  private HttpResponse<String> removeMember(
      ConsoleUser caller, UUID organization, ConsoleUser member) throws Exception {
    return http.delete(memberPath(organization, member), fixtures.token(caller));
  }

  private HttpResponse<String> changeMemberRole(
      ConsoleUser caller, UUID organization, ConsoleUser member, String role) throws Exception {
    return http.send(
        "PATCH",
        memberPath(organization, member),
        fixtures.token(caller),
        "{\"role\": \"" + role + "\"}");
  }

  /** The one {@code INVITATION_REVOKED} audit row of the invitation. */
  private Map<String, Object> revocationOf(UUID organization, UUID invitation) {
    List<Map<String, Object>> rows =
        fixtures.auditRows(organization).stream()
            .filter(row -> "INVITATION_REVOKED".equals(row.get("action")))
            .filter(row -> invitation.equals(row.get("target_id")))
            .toList();
    assertThat(rows).hasSize(1);
    return rows.getFirst();
  }

  private static String invitationsPath(UUID organization) {
    return "/v1/console/organizations/" + organization + "/invitations";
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

  private HttpResponse<String> revoke(ConsoleUser caller, UUID organization, UUID invitation)
      throws Exception {
    return http.delete(invitationsPath(organization) + "/" + invitation, fixtures.token(caller));
  }

  private HttpResponse<String> accept(ConsoleUser user, String token) throws Exception {
    return acceptWith(fixtures.token(user), token);
  }

  private HttpResponse<String> acceptWith(String accessToken, String token) throws Exception {
    return http.send("POST", ACCEPT, accessToken, "{\"token\": \"" + token + "\"}");
  }

  private UUID invitationId(HttpResponse<String> created) {
    return UUID.fromString(
        mapper.readTree(created.body()).path("invitation").path("id").asString());
  }

  /** The token from the accept link in the invitee's email (docs/EMAIL_PLAN.md E3). */
  private String tokenOf(HttpResponse<String> created) {
    UUID invitationId =
        UUID.fromString(mapper.readTree(created.body()).path("invitation").path("id").asString());
    return new InvitationMailbox(jdbc, emailCipher).token(invitationId);
  }

  private void assertInvalid(HttpResponse<String> response) {
    OpenApiContract.expect(response, 404);
    assertThat(type(response)).isEqualTo(INVALID);
  }

  private String type(HttpResponse<String> response) {
    return mapper.readTree(response.body()).path("type").asString();
  }

  private String detail(HttpResponse<String> response) {
    return mapper.readTree(response.body()).path("detail").asString();
  }

  private JsonNode withoutTimestamp(HttpResponse<String> response) {
    ObjectNode body = (ObjectNode) mapper.readTree(response.body());
    assertThat(body.has("timestamp")).isTrue();
    body.remove("timestamp");
    return body;
  }

  private int invitationsTo(String email) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM organization_invitations WHERE email_normalized = lower(?)",
        Integer.class,
        email);
  }

  /**
   * The advisory key of an address, computed here: the first eight bytes, big-endian, of the
   * SHA-256 of its UTF-8 bytes.
   */
  private static long addressKey(String normalizedEmail) throws Exception {
    byte[] digest =
        MessageDigest.getInstance("SHA-256")
            .digest(normalizedEmail.getBytes(StandardCharsets.UTF_8));
    return ByteBuffer.wrap(digest).getLong();
  }

  /** True while another backend of this database waits for an advisory lock. */
  private boolean waitingOnAddress() {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM pg_stat_activity
            WHERE datname = current_database() AND pid <> pg_backend_pid()
              AND wait_event_type = 'Lock' AND wait_event = 'advisory'
            """,
            Integer.class)
        == 1;
  }

  /** True while another backend waits for a row lock in acceptance's user-row statement. */
  private boolean waitingOnUserRow() {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM pg_stat_activity
            WHERE datname = current_database() AND pid <> pg_backend_pid()
              AND wait_event_type = 'Lock'
              AND query LIKE '%status, email_normalized, email_verified FROM users%'
            """,
            Integer.class)
        == 1;
  }

  private static void execute(Connection connection, String sql, Object... parameters)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int index = 0; index < parameters.length; index++) {
        statement.setObject(index + 1, parameters[index]);
      }
      statement.execute();
    }
  }
}
