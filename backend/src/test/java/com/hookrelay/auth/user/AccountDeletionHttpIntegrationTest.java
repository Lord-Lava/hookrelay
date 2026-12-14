package com.hookrelay.auth.user;

import static com.hookrelay.testsupport.console.ConsoleFixtures.members;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import com.hookrelay.auth.keycloak.KeycloakAdminClient;
import com.hookrelay.auth.user.UserOffboardingRepository.PendingDeletion;
import com.hookrelay.organization.domain.InvitationAddressLock;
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
import com.hookrelay.testsupport.keycloak.KeycloakAdminStub;
import com.hookrelay.testsupport.oidc.TestOidcProvider;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import com.hookrelay.testsupport.sql.PsqlProcedure;
import com.hookrelay.testsupport.sql.PsqlProcedure.Result;
import com.hookrelay.testsupport.time.Poll;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.invocation.InvocationOnMock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Account deletion over real HTTP ({@code docs/AUTH_PLAN.md} step A.7, H.1, I and J): the
 * application on a random port with the console enabled against {@link TestOidcProvider}, real
 * PostgreSQL, and {@link KeycloakAdminStub} as Keycloak's token endpoint and Admin REST API.
 *
 * <p>The Keycloak admin client is a Mockito spy that records, on every call, whether the calling
 * thread has an active database transaction; after each test the record must hold calls and only
 * {@code false} (criterion M.2: no Keycloak call while a transaction is open). The races are
 * coordinated by row locks a second connection holds and by held stub answers, and observed through
 * {@code pg_stat_activity} with bounded polling; nothing sleeps.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AccountDeletionHttpIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final TestOidcProvider OIDC = TestOidcProvider.start();
  private static final KeycloakAdminStub KEYCLOAK = KeycloakAdminStub.start();
  private static final String ME = "/v1/console/me";
  private static final Map<String, String> CONFIRMED =
      Map.of(
          AccountDeletionNotConfirmedException.HEADER, AccountDeletionNotConfirmedException.VALUE);
  private static final String ADDRESS_UNAVAILABLE =
      "urn:hookrelay:problem:invitation-address-unavailable";
  private static final Duration LOCK_WAIT = Duration.ofSeconds(10);
  private static final Path IDENTITY_OPERATIONS = Path.of("../docs/identity-operations.md");
  private static final String DATA_SUBJECT_DELETION =
      "Deleting the account of a data subject who cannot sign in";
  private static final String ORGANIZATIONS_LOCK = "%FROM organizations WHERE id = ANY(%";
  private static final String ORGANIZATION_LOCK =
      "%FROM organizations WHERE id = $1 AND deactivated_at IS NULL FOR NO KEY UPDATE%";
  private static final String DELETION_USER_LOCK =
      "%deletion_email_confirmed%FROM users WHERE id = $1%";
  private static final String ACCEPTANCE_USER_LOCK =
      "%status, email_normalized, email_verified FROM users WHERE id = $1 FOR NO KEY UPDATE%";

  @DynamicPropertySource
  static void console(DynamicPropertyRegistry registry) {
    OIDC.register(registry);
    KEYCLOAK.register(registry);
    // Invitations reach the invitee by email only (docs/EMAIL_PLAN.md E3)
    EmailContexts.enableCapture(registry);
  }

  @AfterAll
  static void stopProviders() {
    OIDC.close();
    KEYCLOAK.close();
  }

  @LocalServerPort private int port;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private ObjectMapper mapper;
  @Autowired private DataSource dataSource;
  @Autowired private EmailContentCipher emailCipher;
  @Autowired private UserOffboardingJob job;
  @Autowired private UserOffboardingService offboarding;
  @Autowired private UserOffboardingRepository offboardingRows;
  @MockitoSpyBean private KeycloakAdminClient keycloakClient;

  private final List<Boolean> transactionDuringKeycloakCall = new CopyOnWriteArrayList<>();
  private final AtomicBoolean crashAfterNextDelete = new AtomicBoolean();
  private ConsoleFixtures fixtures;
  private ConsoleHttp http;

  @BeforeEach
  void open() throws Exception {
    fixtures = new ConsoleFixtures(jdbc, OIDC);
    http = new ConsoleHttp(port);
    KEYCLOAK.reset();
    transactionDuringKeycloakCall.clear();
    crashAfterNextDelete.set(false);
    doAnswer(this::recordTransaction).when(keycloakClient).getUser(anyString());
    doAnswer(this::deleteRecordingTransaction).when(keycloakClient).deleteUser(anyString());
  }

  @AfterEach
  void cleanUp() {
    http.close();
    fixtures.truncate();
    // Criterion M.2: no Keycloak call ran inside a database transaction.
    assertThat(transactionDuringKeycloakCall)
        .as("transaction active during a Keycloak admin call")
        .doesNotContain(true);
  }

  // ==================== DELETE ====================

  @Test
  void givenMemberOnly_whenDeleteMe_then204UserAnonymisedAndMembershipsRemoved() throws Exception {
    // Given: a developer of an organization with an owner; Keycloak holds the developer
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser member = keycloakUser(fixtures.user("member"));
    UUID organization = fixtures.organization("Acme", members(owner, "owner", member, "developer"));
    String token = fixtures.token(member);

    // When
    HttpResponse<String> response = deleteMe(token);

    // Then: 204, the Keycloak user deleted, the row anonymised, the membership gone and audited
    OpenApiContract.expect(response, 204);
    assertThat(response.body()).isEmpty();
    assertThat(KEYCLOAK.hasUser(member.subject())).isFalse();
    assertAnonymised(member);
    assertThat(fixtures.role(organization, member.id())).isNull();
    assertThat(fixtures.role(organization, owner.id())).isEqualTo("owner");
    List<Map<String, Object>> audit = fixtures.auditRows(organization);
    assertThat(audit).hasSize(1);
    assertThat(audit.getFirst())
        .containsEntry("action", "USER_DELETED")
        .containsEntry("target_type", "USER")
        .containsEntry("target_id", member.id())
        .containsEntry("actor_type", "USER")
        .containsEntry("actor_user_id", member.id())
        .containsEntry("details", "{\"role\": \"developer\"}");
    // Then: the still-valid token is refused from the next request on
    OpenApiContract.expect(http.get(ME, token), 401);
    assertThat(transactionDuringKeycloakCall).hasSize(2);
  }

  @Test
  void givenSoleOwnerOfActiveOrganization_whenDeleteMe_then409LastOwnerWithOrganizationIds()
      throws Exception {
    // Given: the only owner of two active organizations, a developer of a third and the only
    // owner of a deactivated one (which does not block)
    ConsoleUser owner = keycloakUser(fixtures.user("owner"));
    ConsoleUser other = fixtures.user("other");
    UUID first = fixtures.organization("First", members(owner, "owner", other, "viewer"));
    UUID second = fixtures.organization("Second", members(owner, "owner"));
    UUID third = fixtures.organization("Third", members(other, "owner", owner, "developer"));
    UUID deactivated = fixtures.organization("Gone", members(owner, "owner"));
    fixtures.deactivate(deactivated);
    String token = fixtures.token(owner);
    assertThat(http.get(ME, token).statusCode()).isEqualTo(200);
    Map<String, Integer> before = fixtures.rowCounts();

    // When
    HttpResponse<String> response = deleteMe(token);

    // Then: the last-owner 409 naming exactly the two active organizations, sorted; nothing
    // changed but the attempt's charge (account-delete is charged on attempt, step A.8)
    OpenApiContract.expect(response, 409);
    OpenApiContract.expectExample(response, "AccountDeletionLastOwner");
    JsonNode body = mapper.readTree(response.body());
    List<String> blocking = new ArrayList<>();
    body.path("organizationIds").forEach(id -> blocking.add(id.asString()));
    assertThat(blocking).containsExactlyElementsOf(sorted(first, second));
    Map<String, Integer> expected = new HashMap<>(before);
    expected.merge("console_action_limits", 1, Integer::sum);
    assertThat(fixtures.rowCounts()).isEqualTo(expected);
    assertThat(deletionCharges(owner)).isOne();
    assertThat(userRow(owner)).containsEntry("status", "ACTIVE");
    assertThat(fixtures.role(third, owner.id())).isEqualTo("developer");
    assertThat(fixtures.role(deactivated, owner.id())).isEqualTo("owner");
    assertThat(KEYCLOAK.hasUser(owner.subject())).isTrue();
    assertThat(KEYCLOAK.adminRequests("DELETE", owner.subject())).isZero();
    assertThat(http.get(ME, token).statusCode()).isEqualTo(200);
  }

  @Test
  void givenSoleOwnerRepeatingDeleteMe_whenQuotaUsed_then429BeforeTheKeycloakLookup()
      throws Exception {
    // Given: the only owner of an active organization, whose deletion is refused with 409
    ConsoleUser owner = keycloakUser(fixtures.user("owner"));
    fixtures.organization("Acme", members(owner, "owner"));
    String token = fixtures.token(owner);

    // When: the default quota's three attempts, then a fourth
    List<Integer> statuses = new ArrayList<>();
    for (int attempt = 0; attempt < 3; attempt++) {
      statuses.add(deleteMe(token).statusCode());
    }
    HttpResponse<String> fourth = deleteMe(token);

    // Then: each refused attempt was charged, so the fourth is 429 without asking Keycloak
    assertThat(statuses).containsExactly(409, 409, 409);
    OpenApiContract.expect(fourth, 429);
    OpenApiContract.expectExample(fourth, "ConsoleRateLimited");
    assertThat(deletionCharges(owner)).isEqualTo(3);
    assertThat(KEYCLOAK.adminRequests("GET", owner.subject())).isEqualTo(3);
    assertThat(transactionDuringKeycloakCall).hasSize(3);
    assertThat(userRow(owner)).containsEntry("status", "ACTIVE");
  }

  @ParameterizedTest(name = "X-Confirm-Delete: [{0}]")
  @ValueSource(
      strings = {
        "<none>",
        "",
        "yes",
        "Delete-My-Account",
        "delete my account",
        "delete-my-account, delete-my-account"
      })
  void givenMissingConfirmationHeader_whenDeleteMe_then400(String confirmation) throws Exception {
    // Given
    ConsoleUser member = keycloakUser(fixtures.user("member"));
    UUID organization = fixtures.organization("Acme", members(member, "owner"));
    String token = fixtures.token(member);
    assertThat(http.get(ME, token).statusCode()).isEqualTo(200);
    Map<String, Integer> before = fixtures.rowCounts();
    Map<String, String> headers =
        "<none>".equals(confirmation)
            ? Map.of()
            : Map.of(AccountDeletionNotConfirmedException.HEADER, confirmation);

    // When
    HttpResponse<String> response = http.send("DELETE", ME, token, null, headers);

    // Then: the fixed 400, no Keycloak call, nothing changed
    OpenApiContract.expect(response, 400);
    assertThat(detail(response)).isEqualTo(AccountDeletionNotConfirmedException.DETAIL);
    assertThat(transactionDuringKeycloakCall).isEmpty();
    assertThat(fixtures.rowCounts()).isEqualTo(before);
    assertThat(fixtures.role(organization, member.id())).isEqualTo("owner");
    assertThat(userRow(member)).containsEntry("status", "ACTIVE");
  }

  @Test
  void givenUnverifiedEmail_whenDeleteMe_then204() throws Exception {
    // Given: a user who never verified the address (and so holds no membership)
    ConsoleUser unverified = keycloakUser(fixtures.user("unverified", false));

    // When
    HttpResponse<String> response = deleteMe(fixtures.token(unverified));

    // Then: no deletion notice to an address Keycloak never confirmed (docs/EMAIL_PLAN.md 8.1)
    OpenApiContract.expect(response, 204);
    assertThat(KEYCLOAK.hasUser(unverified.subject())).isFalse();
    assertAnonymised(unverified);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM email_messages WHERE kind = 'ACCOUNT_DELETION_REQUESTED'",
                Integer.class))
        .isZero();
  }

  // ==================== EMAIL (docs/EMAIL_PLAN.md E4, Section 14.2) ====================

  @Test
  void
      givenAccountDeleted_whenTransactionTwoCommits_thenNoticeQueuedOtherMailsCancelledAndAddressesErased()
          throws Exception {
    // Given: a member with a waiting and a terminal security mail, and the owner's own mail
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser member = keycloakUser(fixtures.user("member"));
    UUID organization = fixtures.organization("Acme", members(owner, "owner", member, "developer"));
    String path = "/v1/console/organizations/" + organization + "/members/" + member.id();
    for (String role : List.of("viewer", "developer")) {
      OpenApiContract.expect(
          http.send("PATCH", path, fixtures.token(owner), "{\"role\": \"" + role + "\"}"), 200);
    }
    UUID terminal =
        jdbc.queryForObject(
            "SELECT id FROM email_messages WHERE recipient_user_id = ? ORDER BY created_at LIMIT 1",
            UUID.class,
            member.id());
    jdbc.update(
        "UPDATE email_messages SET state = 'CANCELLED', last_error_code = 'EMAIL_DISABLED',"
            + " terminal_at = now(), content_ciphertext = NULL, content_nonce = NULL,"
            + " content_key_version = NULL WHERE id = ?",
        terminal);

    // When
    OpenApiContract.expect(deleteMe(fixtures.token(member)), 204);

    // Then: the member's mails keep no address; the waiting one is cancelled; the deletion notice
    // waits with the confirmed address, without an organization; the owner's mails are untouched
    List<Map<String, Object>> rows =
        jdbc.queryForList(
            "SELECT kind, state, last_error_code, recipient_address, organization_id"
                + " FROM email_messages WHERE recipient_user_id = ? ORDER BY created_at",
            member.id());
    assertThat(rows).hasSize(3);
    assertThat(rows.subList(0, 2))
        .allSatisfy(row -> {
          assertThat(row.get("state")).isEqualTo("CANCELLED");
          assertThat(row.get("recipient_address")).isNull();
        });
    assertThat(rows.get(1)).containsEntry("last_error_code", "RECIPIENT_DELETED");
    assertThat(rows.get(2))
        .containsEntry("kind", "ACCOUNT_DELETION_REQUESTED")
        .containsEntry("state", "PENDING")
        .containsEntry("organization_id", null)
        .containsEntry("recipient_address", member.email().toLowerCase(Locale.ROOT));
    assertThat(
            jdbc.queryForList(
                "SELECT state FROM email_messages WHERE recipient_user_id = ?",
                String.class,
                owner.id()))
        .containsOnly("PENDING")
        .hasSize(2);
  }

  @Test
  void
      givenUnverifiedAccount_whenDeleted_thenOtherOrganizationsInvitationUntouchedAndAddressCanBeInvited()
          throws Exception {
    // Given: an unverified user holding an address that two other organizations invited, one
    // pending and one expired but not revoked
    ConsoleUser unverified = keycloakUser(fixtures.user("unverified", false));
    ConsoleUser owner = fixtures.user("owner");
    UUID pendingOrganization = fixtures.organization("Pending", members(owner, "owner"));
    UUID expiredOrganization = fixtures.organization("Expired", members(owner, "owner"));
    UUID during = fixtures.organization("During", members(owner, "owner"));
    UUID after = fixtures.organization("After", members(owner, "owner"));
    StoredInvitation pending =
        fixtures.invitation(pendingOrganization, unverified.email(), "viewer", owner.id());
    StoredInvitation expired =
        fixtures.expiredInvitation(expiredOrganization, unverified.email(), "viewer", owner.id());
    Map<String, Object> pendingBefore = fixtures.invitationRow(pending.id());
    Map<String, Object> expiredBefore = fixtures.invitationRow(expired.id());
    KEYCLOAK.failNextDeletes(1);

    // When: the deletion is pending (the Keycloak deletion failed once), then completes
    OpenApiContract.expect(deleteMe(fixtures.token(unverified)), 202);
    HttpResponse<String> whilePending = invite(owner, during, unverified.email(), "viewer");
    assertThat(job.runOnce().finalized()).isOne();
    HttpResponse<String> afterwards = invite(owner, after, unverified.email(), "viewer");

    // Then: both invitations stay open and unchanged, and the address can be invited during and
    // after the deletion
    assertThat(fixtures.invitationRow(pending.id())).isEqualTo(pendingBefore);
    assertThat(fixtures.invitationRow(expired.id())).isEqualTo(expiredBefore);
    OpenApiContract.expect(whilePending, 201);
    OpenApiContract.expect(afterwards, 201);
    assertThat(openInvitationsTo(unverified.email())).isEqualTo(4);
    assertThat(fixtures.auditRows(pendingOrganization)).noneMatch(this::revokedByDeletion);
    assertAnonymised(unverified);
  }

  @Test
  void givenDeletedUsersOpenInvitations_whenAccepted_then404AndRevokedBySystem() throws Exception {
    // Given: a second owner of an organization invites another address of theirs as owner and a
    // developer; a pending deletion would leave the organization with its first owner
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser leaving = keycloakUser(fixtures.user("leaving"));
    ConsoleUser alt = fixtures.user("alt");
    ConsoleUser developer = fixtures.user("developer");
    UUID organization = fixtures.organization("Acme", members(owner, "owner", leaving, "owner"));
    HttpResponse<String> ownerInvitation = invite(leaving, organization, alt.email(), "owner");
    HttpResponse<String> developerInvitation =
        invite(leaving, organization, developer.email(), "developer");
    OpenApiContract.expect(ownerInvitation, 201);
    OpenApiContract.expect(developerInvitation, 201);
    String ownerToken = invitationTokenOf(ownerInvitation);
    String developerToken = invitationTokenOf(developerInvitation);

    // When: the inviter deletes the account, then the invitees accept
    OpenApiContract.expect(deleteMe(fixtures.token(leaving)), 204);
    HttpResponse<String> asOwner = accept(fixtures.token(alt), ownerToken);
    HttpResponse<String> asDeveloper = accept(fixtures.token(developer), developerToken);

    // Then: both invitations were revoked with the deletion, one SYSTEM audit row each
    OpenApiContract.expect(asOwner, 404);
    OpenApiContract.expect(asDeveloper, 404);
    assertThat(type(asOwner)).isEqualTo("urn:hookrelay:problem:invitation-invalid");
    assertThat(fixtures.role(organization, alt.id())).isNull();
    assertThat(fixtures.role(organization, developer.id())).isNull();
    assertThat(fixtures.openInvitations(organization)).isZero();
    assertThat(
            fixtures.auditRows(organization).stream()
                .filter(row -> "INVITATION_REVOKED".equals(row.get("action")))
                .toList())
        .hasSize(2)
        .allSatisfy(row -> {
          assertThat(row).containsEntry("actor_type", "SYSTEM");
          assertThat(String.valueOf(row.get("details"))).contains("\"creator-deleted\"");
        });
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = {"newer token changed the stored address", "Keycloak changed it first"})
  void givenStaleVerifiedToken_whenDeleteMeRequested_thenOtherHoldersInvitationNotRevoked(
      String staleness) throws Exception {
    // Given: a user whose verified address A now belongs to someone else, invited by another
    // organization
    ConsoleUser leaving = fixtures.user("leaving");
    String stale = leaving.email();
    String current = "current-" + leaving.email();
    ConsoleUser owner = fixtures.user("owner");
    UUID inviting = fixtures.organization("Inviting", members(owner, "owner"));
    UUID another = fixtures.organization("Another", members(owner, "owner"));
    StoredInvitation invitation = fixtures.invitation(inviting, stale, "developer", owner.id());
    Map<String, Object> invitationBefore = fixtures.invitationRow(invitation.id());
    Instant earlier = Instant.now().minus(2, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);
    String staleToken = token(leaving, stale, true, earlier);
    assertThat(http.get(ME, staleToken).statusCode()).isEqualTo(200);
    if (staleness.startsWith("newer token")) {
      // a newer token moved the stored address to an unverified one
      String newer = token(leaving, current, false, earlier.plusSeconds(60));
      assertThat(http.get(ME, newer).statusCode()).isEqualTo(200);
      assertThat(userRow(leaving)).containsEntry("email", current);
    } else {
      // the row still holds the verified address; Keycloak changed it before any new token
      assertThat(userRow(leaving))
          .containsEntry("email", stale)
          .containsEntry("email_verified", true);
    }
    KEYCLOAK.putUser(leaving.subject(), current, false);

    // When: the stale verified token deletes the account
    HttpResponse<String> response = deleteMe(staleToken);

    // Then: deleted, the other holder's invitation untouched, and the address can be invited
    OpenApiContract.expect(response, 204);
    assertThat(fixtures.invitationRow(invitation.id())).isEqualTo(invitationBefore);
    assertThat(fixtures.auditRows(inviting)).noneMatch(this::revokedByDeletion);
    OpenApiContract.expect(invite(owner, another, stale, "viewer"), 201);
    assertThat(openInvitationsTo(stale)).isEqualTo(2);
    assertAnonymised(leaving);
  }

  // ==================== KEYCLOAK UNAVAILABLE ====================

  @Test
  void givenKeycloakDown_whenDeleteMe_then202AndUserCannotCallConsole() throws Exception {
    // Given
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser member = keycloakUser(fixtures.user("member"));
    UUID organization = fixtures.organization("Acme", members(owner, "owner", member, "viewer"));
    String token = fixtures.token(member);
    KEYCLOAK.available(false);

    // When
    HttpResponse<String> response = deleteMe(token);

    // Then: 202 DELETION_PENDING, closed for the console, memberships removed, the address no
    // longer treated as verified (live ownership unconfirmed), the Keycloak user still there
    OpenApiContract.expect(response, 202);
    assertThat(mapper.readTree(response.body()).path("status").asString())
        .isEqualTo("DELETION_PENDING");
    OpenApiContract.expect(http.get(ME, token), 401);
    assertThat(fixtures.role(organization, member.id())).isNull();
    assertThat(userRow(member))
        .containsEntry("status", "DELETION_PENDING")
        .containsEntry("deletion_email_confirmed", false)
        .containsEntry("email_verified", false)
        .containsEntry("email", member.email());
    assertThat(KEYCLOAK.hasUser(member.subject())).isTrue();
  }

  @Test
  void givenPendingDeletion_whenJobRunsAfterKeycloakRecovers_thenDeleted() throws Exception {
    // Given: a deletion left pending while Keycloak was down; a run while it is still down
    ConsoleUser member = keycloakUser(fixtures.user("member"));
    KEYCLOAK.available(false);
    OpenApiContract.expect(deleteMe(fixtures.token(member)), 202);
    UserOffboardingJob.Run down = job.runOnce();
    assertThat(down.failed()).isOne();
    assertThat(userRow(member)).containsEntry("status", "DELETION_PENDING");

    // When: Keycloak recovers
    KEYCLOAK.available(true);
    UserOffboardingJob.Run recovered = job.runOnce();

    // Then: confirmed live, the Keycloak user deleted and the row anonymised
    assertThat(recovered.finalized()).isOne();
    assertThat(KEYCLOAK.hasUser(member.subject())).isFalse();
    assertAnonymised(member);
    assertThat(job.runOnce().read()).isZero();
  }

  @Test
  void
      givenKeycloakDownInPhaseOne_whenJobConfirmsVerifiedAddressAndCrashesBeforeTxTwoReturning404NextRun_thenInvitationsRevokedBeforeDeleteAndPostCrashRetrySweepsAndFinalizes()
          throws Exception {
    // Given: a verified member whose address two organizations it is not a member of invited
    // (one pending, one expired); Keycloak was down during phase 1, so nothing outside the
    // user's own memberships changed
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser leaving = keycloakUser(fixtures.user("leaving"));
    UUID own = fixtures.organization("Own", members(owner, "owner", leaving, "developer"));
    UUID pendingOrganization = fixtures.organization("Pending", members(owner, "owner"));
    UUID expiredOrganization = fixtures.organization("Expired", members(owner, "owner"));
    UUID straggling = fixtures.organization("Straggling", members(owner, "owner"));
    fixtures.invitation(pendingOrganization, leaving.email(), "viewer", owner.id());
    fixtures.expiredInvitation(expiredOrganization, leaving.email(), "admin", owner.id());
    KEYCLOAK.available(false);
    OpenApiContract.expect(deleteMe(fixtures.token(leaving)), 202);
    assertThat(openInvitationsTo(leaving.email())).isEqualTo(2);
    assertThat(userRow(leaving)).containsEntry("deletion_email_confirmed", false);

    // When: Keycloak recovers; the job confirms the address, revokes, deletes the Keycloak user and
    // crashes before transaction 2
    KEYCLOAK.available(true);
    AtomicInteger openAtDelete = new AtomicInteger(-1);
    AtomicBoolean confirmedAtDelete = new AtomicBoolean();
    KEYCLOAK.beforeDelete(subject -> {
      openAtDelete.set(openInvitationsTo(leaving.email()));
      confirmedAtDelete.set(Boolean.TRUE.equals(userRow(leaving).get("deletion_email_confirmed")));
    });
    crashAfterNextDelete.set(true);
    UserOffboardingJob.Run crashed = job.runOnce();

    // Then: the confirmation and the revocations had committed before the deletion
    assertThat(crashed.failed()).isOne();
    assertThat(openAtDelete.get()).isZero();
    assertThat(confirmedAtDelete.get()).isTrue();
    assertThat(KEYCLOAK.hasUser(leaving.subject())).isFalse();
    assertThat(userRow(leaving))
        .containsEntry("status", "DELETION_PENDING")
        .containsEntry("deletion_email_confirmed", true)
        .containsEntry("email_verified", true);

    // When: an invitation to the address that slipped in outside the API, then the next run and a
    // concurrent second worker, both answered 404 by Keycloak
    StoredInvitation straggler =
        fixtures.invitation(straggling, leaving.email(), "viewer", owner.id());
    PendingDeletion pending = offboardingRows.pendingDeletions(null, 10).getFirst();
    List<Boolean> finalized = Races.race(2, () -> offboarding.retry(pending));

    // Then: finalized once, the straggler swept, no open invitation to the address anywhere and
    // none listed, the confirmation flag cleared
    assertThat(finalized).containsExactlyInAnyOrder(true, false);
    assertThat(KEYCLOAK.adminRequests("DELETE", leaving.subject())).isEqualTo(3);
    assertAnonymised(leaving);
    assertThat(openInvitationsTo(leaving.email())).isZero();
    assertThat(fixtures.invitationRow(straggler.id()).get("revoked_by_user_id"))
        .isEqualTo(leaving.id());
    for (UUID organization : List.of(pendingOrganization, expiredOrganization, straggling)) {
      assertThat(fixtures.auditRows(organization)).filteredOn(this::revokedByDeletion).hasSize(1);
      HttpResponse<String> list = invitations(owner, organization);
      OpenApiContract.expect(list, 200);
      assertThat(list.body()).doesNotContain(leaving.email());
    }
    assertThat(fixtures.role(own, leaving.id())).isNull();
    // Then: once finalized, the address can be invited again
    OpenApiContract.expect(invite(owner, pendingOrganization, leaving.email(), "viewer"), 201);
  }

  // ==================== INVITATIONS AND AUDIT AFTER DELETION ====================

  @Test
  void givenDeletedUser_whenAuditRead_thenActorShownWithoutEmail() throws Exception {
    // Given: an admin renamed the organization and invited another address, then deleted the
    // account; another organization still holds an open invitation the admin created there before
    // leaving it (a row from before creators' invitations were revoked with them)
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser admin = keycloakUser(fixtures.user("admin"));
    UUID organization = fixtures.organization("Acme", members(owner, "owner", admin, "admin"));
    UUID former = fixtures.organization("Former", members(owner, "owner"));
    fixtures.invitation(former, "earlier@example.com", "viewer", admin.id());
    String adminToken = fixtures.token(admin);
    OpenApiContract.expect(
        http.send(
            "PATCH",
            "/v1/console/organizations/" + organization,
            adminToken,
            "{\"name\": \"Renamed\"}"),
        200);
    OpenApiContract.expect(invite(admin, organization, "someone-else@example.com", "viewer"), 201);
    OpenApiContract.expect(deleteMe(adminToken), 204);

    // When
    HttpResponse<String> audit =
        http.get(
            "/v1/console/organizations/" + organization + "/audit-events", fixtures.token(owner));
    HttpResponse<String> memberList =
        http.get("/v1/console/organizations/" + organization + "/members", fixtures.token(owner));
    HttpResponse<String> invitationList = invitations(owner, organization);
    HttpResponse<String> formerList = invitations(owner, former);

    // Then: the admin's rows keep its user ID without an email; no response holds the address.
    // The invitation the admin sent from the organization it left was revoked with it.
    OpenApiContract.expect(audit, 200);
    List<JsonNode> byAdmin = new ArrayList<>();
    mapper
        .readTree(audit.body())
        .path("events")
        .forEach(event -> {
          if (admin.id().toString().equals(event.path("actor").path("userId").asString())) {
            byAdmin.add(event);
          }
        });
    assertThat(byAdmin)
        .extracting(event -> event.path("action").asString())
        .containsExactlyInAnyOrder("ORGANIZATION_RENAMED", "INVITATION_CREATED", "USER_DELETED");
    assertThat(byAdmin)
        .allSatisfy(event -> assertThat(event.path("actor").path("email").isNull()).isTrue());
    List<String> revokers = new ArrayList<>();
    mapper
        .readTree(audit.body())
        .path("events")
        .forEach(event -> {
          if ("INVITATION_REVOKED".equals(event.path("action").asString())) {
            revokers.add(event.path("actor").path("type").asString());
          }
        });
    assertThat(revokers).containsExactly("SYSTEM");
    OpenApiContract.expect(memberList, 200);
    OpenApiContract.expect(invitationList, 200);
    assertThat(mapper.readTree(invitationList.body()).path("invitations").isEmpty()).isTrue();
    OpenApiContract.expect(formerList, 200);
    JsonNode creator =
        mapper.readTree(formerList.body()).path("invitations").get(0).path("createdBy");
    assertThat(creator.path("userId").asString()).isEqualTo(admin.id().toString());
    assertThat(creator.path("email").isNull()).isTrue();
    for (HttpResponse<String> response : List.of(audit, memberList, invitationList, formerList)) {
      assertThat(response.body()).doesNotContain(admin.email());
    }
  }

  @Test
  void
      givenOpenInvitationsAcrossOrganizations_whenInviteeDeleted_thenAllRevokedAndAddressAbsentFromInvitationLists()
          throws Exception {
    // Given: a verified invitee with a membership, invited by its own organization's peer and by
    // two organizations it is not a member of (one invitation pending, one expired, not revoked),
    // and an invitation it created for another address
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser invitee = keycloakUser(fixtures.user("invitee"));
    UUID own = fixtures.organization("Own", members(owner, "owner", invitee, "viewer"));
    UUID pendingOrganization = fixtures.organization("Pending", members(owner, "owner"));
    UUID expiredOrganization = fixtures.organization("Expired", members(owner, "owner"));
    fixtures.invitation(own, invitee.email(), "admin", owner.id());
    fixtures.invitation(pendingOrganization, invitee.email(), "developer", owner.id());
    fixtures.expiredInvitation(expiredOrganization, invitee.email(), "viewer", owner.id());
    StoredInvitation created =
        fixtures.invitation(own, "colleague@example.com", "viewer", invitee.id());
    KEYCLOAK.failNextDeletes(1);

    // When: the deletion is pending
    OpenApiContract.expect(deleteMe(fixtures.token(invitee)), 202);

    // Then: every invitation to the address is revoked in all three organizations, audited by the
    // system without the address or the user, absent from every list, and the address cannot be
    // invited while the deletion is pending; the invitation the invitee created is revoked too,
    // because its creator left the organization
    assertThat(userRow(invitee))
        .containsEntry("status", "DELETION_PENDING")
        .containsEntry("deletion_email_confirmed", true);
    assertThat(openInvitationsTo(invitee.email())).isZero();
    for (UUID organization : List.of(own, pendingOrganization, expiredOrganization)) {
      List<Map<String, Object>> revoked =
          fixtures.auditRows(organization).stream().filter(this::revokedByDeletion).toList();
      assertThat(revoked).hasSize(1);
      assertThat(revoked.getFirst())
          .containsEntry("actor_type", "SYSTEM")
          .containsEntry("actor_user_id", null);
      assertThat(revoked.getFirst().get("details").toString())
          .doesNotContain(invitee.email())
          .doesNotContain(invitee.id().toString());
      assertInvitationListWithout(owner, organization, invitee.email());
    }
    assertThat(fixtures.invitationRow(created.id()).get("revoked_at")).isNotNull();
    assertThat(fixtures.auditRows(own))
        .filteredOn(row -> created.id().equals(row.get("target_id")))
        .singleElement()
        .satisfies(row -> {
          assertThat(row).containsEntry("action", "INVITATION_REVOKED");
          assertThat(row).containsEntry("actor_type", "SYSTEM");
          assertThat(row.get("details").toString()).contains("\"creator-deleted\"");
        });
    HttpResponse<String> blocked = invite(owner, pendingOrganization, invitee.email(), "viewer");
    OpenApiContract.expect(blocked, 409);
    assertThat(type(blocked)).isEqualTo(ADDRESS_UNAVAILABLE);

    // When: the job completes the deletion
    assertThat(job.runOnce().finalized()).isOne();

    // Then: still absent everywhere, and invitable again
    assertAnonymised(invitee);
    for (UUID organization : List.of(own, pendingOrganization, expiredOrganization)) {
      assertInvitationListWithout(owner, organization, invitee.email());
    }
    OpenApiContract.expect(invite(owner, expiredOrganization, invitee.email(), "viewer"), 201);
  }

  /** Who comes first in the address race. */
  enum Order {
    /** The deletion holds the address lock; the invitation waits and is refused. */
    DELETION_FIRST,
    /** The invitation holds the address lock; the deletion waits and revokes it. */
    INVITATION_FIRST,
    /** Keycloak is down in phase 1; the invitation is allowed and the job revokes it. */
    JOB_RETRY
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(Order.class)
  void
      givenConcurrentInviteCreationDuringDeletion_whenSerializedOnAddressLockAndFinalized_thenNoOpenInvitationRemainsAndPostFinalizationInviteSucceeds(
          Order order) throws Exception {
    // Given: a verified member whose address another organization has invited, and a third
    // organization that invites the address while the deletion runs
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser leaving = keycloakUser(fixtures.user("leaving"));
    fixtures.organization("Own", members(owner, "owner", leaving, "developer"));
    UUID inviting = fixtures.organization("Inviting", members(owner, "owner"));
    UUID racing = fixtures.organization("Racing", members(owner, "owner"));
    fixtures.invitation(inviting, leaving.email(), "viewer", owner.id());
    String token = fixtures.token(leaving);
    assertThat(http.get(ME, token).statusCode()).isEqualTo(200);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    Future<HttpResponse<String>> deletion = null;
    Future<HttpResponse<String>> invitation = null;
    try {
      switch (order) {
        case DELETION_FIRST -> {
          CountDownLatch releaseDelete = new CountDownLatch(1);
          KEYCLOAK.holdDeletes(releaseDelete);
          try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            execute(
                blocker, "SELECT 1 FROM organizations WHERE id = ? FOR NO KEY UPDATE", inviting);
            deletion = executor.submit(() -> deleteMe(token));
            Poll.until(
                LOCK_WAIT,
                "phase 1 waits on an organization lock",
                () -> waiting(ORGANIZATIONS_LOCK));
            invitation = executor.submit(() -> invite(owner, racing, leaving.email(), "viewer"));
            Poll.until(
                LOCK_WAIT, "invitation creation waits on the address lock", this::waitingOnAddress);
            blocker.commit();
          }
          // Then: after phase 1 committed DELETION_PENDING, the invitation is refused
          HttpResponse<String> refused = invitation.get(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS);
          OpenApiContract.expect(refused, 409);
          assertThat(type(refused)).isEqualTo(ADDRESS_UNAVAILABLE);
          releaseDelete.countDown();
          OpenApiContract.expect(deletion.get(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS), 204);
        }
        case INVITATION_FIRST -> {
          try (Connection blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            execute(blocker, "SELECT 1 FROM organizations WHERE id = ? FOR NO KEY UPDATE", racing);
            invitation = executor.submit(() -> invite(owner, racing, leaving.email(), "viewer"));
            Poll.until(
                LOCK_WAIT,
                "invitation creation waits on its organization",
                () -> waiting(ORGANIZATION_LOCK));
            deletion = executor.submit(() -> deleteMe(token));
            Poll.until(LOCK_WAIT, "phase 1 waits on the address lock", this::waitingOnAddress);
            blocker.commit();
          }
          // Then: the invitation commits first and phase 1 finds and revokes it
          OpenApiContract.expect(invitation.get(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS), 201);
          OpenApiContract.expect(deletion.get(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS), 204);
          assertThat(fixtures.auditRows(racing)).filteredOn(this::revokedByDeletion).hasSize(1);
        }
        case JOB_RETRY -> {
          KEYCLOAK.available(false);
          OpenApiContract.expect(deleteMe(token), 202);
          // Then: an unconfirmed deletion does not block the address
          OpenApiContract.expect(invite(owner, racing, leaving.email(), "viewer"), 201);
          KEYCLOAK.available(true);
          AtomicInteger openAtDelete = new AtomicInteger(-1);
          KEYCLOAK.beforeDelete(subject -> openAtDelete.set(openInvitationsTo(leaving.email())));
          assertThat(job.runOnce().finalized()).isOne();
          assertThat(openAtDelete.get()).isZero();
          assertThat(fixtures.auditRows(racing)).filteredOn(this::revokedByDeletion).hasSize(1);
        }
      }
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), deletion, invitation);
    }

    // Then: finalized, no open invitation to the address remains, and a new one succeeds
    assertAnonymised(leaving);
    assertThat(openInvitationsTo(leaving.email())).isZero();
    HttpResponse<String> fresh = invite(owner, racing, leaving.email(), "viewer");
    OpenApiContract.expect(fresh, 201);
    assertThat(openInvitationsTo(leaving.email())).isOne();
  }

  @ParameterizedTest(name = "deletion first: {0}")
  @ValueSource(booleans = {true, false})
  void givenAcceptAlreadyAuthenticated_whenDeletionCommitsBeforeUserLock_then401AndNoMembership(
      boolean deletionFirst) throws Exception {
    // Given: a verified member, already authenticated, with an open invitation of another
    // organization to its address
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser leaving = keycloakUser(fixtures.user("leaving"));
    UUID own = fixtures.organization("Own", members(owner, "owner", leaving, "developer"));
    UUID inviting = fixtures.organization("Inviting", members(owner, "owner"));
    StoredInvitation invitation =
        fixtures.invitation(inviting, leaving.email(), "viewer", owner.id());
    String token = fixtures.token(leaving);
    assertThat(http.get(ME, token).statusCode()).isEqualTo(200);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    Future<HttpResponse<String>> deletion = null;
    Future<HttpResponse<String>> acceptance = null;
    try (Connection blocker = dataSource.getConnection()) {
      blocker.setAutoCommit(false);
      if (deletionFirst) {
        // When: the deletion holds the user row and waits for an organization; the acceptance
        // then waits for the user row
        execute(blocker, "SELECT 1 FROM organizations WHERE id = ? FOR NO KEY UPDATE", own);
        deletion = executor.submit(() -> deleteMe(token));
        Poll.until(
            LOCK_WAIT, "phase 1 waits on an organization lock", () -> waiting(ORGANIZATIONS_LOCK));
        acceptance = executor.submit(() -> accept(token, invitation.token()));
        Poll.until(
            LOCK_WAIT, "acceptance waits on the user row", () -> waiting(ACCEPTANCE_USER_LOCK));
      } else {
        // When: the acceptance holds the user row and waits for its organization; the deletion
        // then waits for the user row
        execute(blocker, "SELECT 1 FROM organizations WHERE id = ? FOR NO KEY UPDATE", inviting);
        acceptance = executor.submit(() -> accept(token, invitation.token()));
        Poll.until(
            LOCK_WAIT, "acceptance waits on its organization", () -> waiting(ORGANIZATION_LOCK));
        deletion = executor.submit(() -> deleteMe(token));
        Poll.until(LOCK_WAIT, "phase 1 waits on the user row", () -> waiting(DELETION_USER_LOCK));
      }
      blocker.commit();
      HttpResponse<String> accepted = acceptance.get(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS);
      HttpResponse<String> deleted = deletion.get(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS);

      // Then: the deletion completes either way; the acceptance re-read the user's status under
      // its lock (401), or it came first and the deletion removed the membership it created
      OpenApiContract.expect(deleted, 204);
      if (deletionFirst) {
        OpenApiContract.expect(accepted, 401);
        assertThat(fixtures.auditRows(inviting))
            .noneMatch(row -> "MEMBERSHIP_ADDED".equals(row.get("action")));
      } else {
        OpenApiContract.expect(accepted, 200);
        assertThat(fixtures.auditRows(inviting))
            .extracting(row -> row.get("action"))
            .containsExactlyInAnyOrder("INVITATION_ACCEPTED", "MEMBERSHIP_ADDED", "USER_DELETED");
      }
    } finally {
      BoundedShutdown.stopOrFail(executor, Duration.ofSeconds(10), deletion, acceptance);
    }
    assertThat(fixtures.role(inviting, leaving.id())).isNull();
    assertThat(fixtures.role(own, leaving.id())).isNull();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM organization_memberships WHERE user_id = ?",
                Integer.class,
                leaving.id()))
        .isZero();
    assertAnonymised(leaving);
  }

  // ==================== OPERATOR PROCEDURE ====================

  @ParameterizedTest(name = "address verified in Keycloak: {0}")
  @ValueSource(booleans = {true, false})
  void givenDataSubjectWhoCannotSignIn_whenOperatorRunsDocumentedPhaseOne_thenJobCompletesDeletion(
      boolean verifiedInKeycloak) throws Exception {
    // Given: a verified developer whose address two other organizations invited (one pending, one
    // expired); Keycloak holds the same address, verified or not
    ConsoleUser owner = fixtures.user("owner");
    ConsoleUser leaving = fixtures.user("leaving");
    KEYCLOAK.putUser(leaving.subject(), leaving.email(), verifiedInKeycloak);
    UUID own = fixtures.organization("Own", members(owner, "owner", leaving, "developer"));
    UUID inviting = fixtures.organization("Inviting", members(owner, "owner"));
    UUID expired = fixtures.organization("Expired", members(owner, "owner"));
    fixtures.invitation(inviting, leaving.email(), "viewer", owner.id());
    fixtures.expiredInvitation(expired, leaving.email(), "admin", owner.id());
    String stillValidToken = fixtures.token(leaving);
    Map<String, String> variables = new HashMap<>();
    variables.put("email", leaving.email().toUpperCase(Locale.ROOT));

    // When: the operator finds the user and runs docs/identity-operations.md's phase 1 with the
    // values Keycloak shows
    List<Result> found = runProcedure(DATA_SUBJECT_DELETION, 0, variables);
    variables.put("user_id", found.getFirst().rows().getFirst().get("id"));
    variables.put("keycloak_email", leaving.email());
    variables.put("keycloak_email_verified", Boolean.toString(verifiedInKeycloak));
    runProcedure(DATA_SUBJECT_DELETION, 1, variables);

    // Then: the documented lock key is the one invitation creation takes; console access ended;
    // the membership removed with an OPERATOR audit row; other organizations' invitations revoked
    // only for an address Keycloak confirmed verified
    assertThat(variables)
        .containsEntry("user_id", leaving.id().toString())
        .containsEntry("address_lock", Long.toString(InvitationAddressLock.key(leaving.email())));
    assertThat(variables.get("confirmed"))
        .isIn(verifiedInKeycloak ? List.of("t", "true") : List.of("f", "false"));
    OpenApiContract.expect(http.get(ME, stillValidToken), 401);
    assertThat(fixtures.role(own, leaving.id())).isNull();
    assertThat(fixtures.auditRows(own))
        .singleElement()
        .satisfies(row ->
            assertThat(row)
                .containsEntry("action", "USER_DELETED")
                .containsEntry("actor_type", "OPERATOR")
                .containsEntry("actor_user_id", null)
                .containsEntry("target_id", leaving.id())
                .containsEntry("details", "{\"role\": \"developer\"}"));
    int openAfterPhaseOne = verifiedInKeycloak ? 0 : 2;
    assertThat(openInvitationsTo(leaving.email())).isEqualTo(openAfterPhaseOne);
    assertThat(userRow(leaving))
        .containsEntry("status", "DELETION_PENDING")
        .containsEntry("deletion_email_confirmed", verifiedInKeycloak)
        .containsEntry("email_verified", verifiedInKeycloak);

    // When: the job's next run
    UserOffboardingJob.Run run = job.runOnce();

    // Then: the Keycloak user deleted and the row anonymised; an unconfirmed address still reached
    // no other organization's invitation
    assertThat(run.finalized()).isOne();
    assertThat(KEYCLOAK.hasUser(leaving.subject())).isFalse();
    assertAnonymised(leaving);
    assertThat(openInvitationsTo(leaving.email())).isEqualTo(openAfterPhaseOne);
    for (UUID organization : List.of(inviting, expired)) {
      assertThat(fixtures.auditRows(organization))
          .filteredOn(this::revokedByDeletion)
          .hasSize(verifiedInKeycloak ? 1 : 0);
    }
  }

  // ==================== HELPERS ====================

  /** Runs block {@code index} of the data-subject procedure as {@code psql} would. */
  private List<Result> runProcedure(String heading, int index, Map<String, String> variables)
      throws SQLException {
    String block = PsqlProcedure.sqlBlocks(IDENTITY_OPERATIONS, heading).get(index);
    try (Connection connection = dataSource.getConnection()) {
      return PsqlProcedure.run(connection, block, variables);
    }
  }

  /** The spy's answer: records the transaction state, then calls Keycloak. */
  private Object recordTransaction(InvocationOnMock invocation) throws Throwable {
    transactionDuringKeycloakCall.add(
        TransactionSynchronizationManager.isActualTransactionActive());
    return invocation.callRealMethod();
  }

  /** As {@link #recordTransaction}; once armed, a crash right after Keycloak deleted the user. */
  private Object deleteRecordingTransaction(InvocationOnMock invocation) throws Throwable {
    Object deleted = recordTransaction(invocation);
    if (crashAfterNextDelete.compareAndSet(true, false)) {
      throw new IllegalStateException(
          "simulated crash between the Keycloak deletion and transaction 2");
    }
    return deleted;
  }

  /** Registers the fixture user in Keycloak with the same address and verification. */
  private ConsoleUser keycloakUser(ConsoleUser user) {
    KEYCLOAK.putUser(user.subject(), user.email(), user.emailVerified());
    return user;
  }

  private String token(ConsoleUser user, String email, boolean verified, Instant issuedAt) {
    return OIDC.token()
        .subject(user.subject())
        .email(email)
        .emailVerified(verified)
        .name(ConsoleFixtures.DISPLAY_NAME)
        .issuedAt(issuedAt)
        .sign();
  }

  private HttpResponse<String> deleteMe(String token) throws Exception {
    return http.send("DELETE", ME, token, null, CONFIRMED);
  }

  private HttpResponse<String> invite(
      ConsoleUser caller, UUID organization, String email, String role) throws Exception {
    ObjectNode body = mapper.createObjectNode();
    body.put("email", email);
    body.put("role", role);
    return http.send(
        "POST",
        "/v1/console/organizations/" + organization + "/invitations",
        fixtures.token(caller),
        mapper.writeValueAsString(body));
  }

  /** The token from the invitee's email of a created invitation (docs/EMAIL_PLAN.md E3). */
  private String invitationTokenOf(HttpResponse<String> created) {
    UUID invitationId =
        UUID.fromString(mapper.readTree(created.body()).path("invitation").path("id").asString());
    return new InvitationMailbox(jdbc, emailCipher).token(invitationId);
  }

  private HttpResponse<String> invitations(ConsoleUser caller, UUID organization) throws Exception {
    return http.get(
        "/v1/console/organizations/" + organization + "/invitations", fixtures.token(caller));
  }

  private HttpResponse<String> accept(String accessToken, String invitationToken) throws Exception {
    return http.send(
        "POST",
        "/v1/console/invitations/accept",
        accessToken,
        "{\"token\": \"" + invitationToken + "\"}");
  }

  private void assertInvitationListWithout(ConsoleUser caller, UUID organization, String email)
      throws Exception {
    HttpResponse<String> list = invitations(caller, organization);
    OpenApiContract.expect(list, 200);
    assertThat(list.body()).doesNotContain(email);
  }

  /** The user's charged account-delete attempts in the current window. */
  private int deletionCharges(ConsoleUser user) {
    return jdbc
        .queryForList(
            "SELECT count FROM console_action_limits WHERE action = 'account-delete'"
                + " AND subject_id = ?",
            Integer.class,
            user.id())
        .stream()
        .findFirst()
        .orElse(0);
  }

  private boolean revokedByDeletion(Map<String, Object> row) {
    return "INVITATION_REVOKED".equals(row.get("action"))
        && String.valueOf(row.get("details")).contains("account-deleted");
  }

  private void assertAnonymised(ConsoleUser user) {
    Map<String, Object> row = userRow(user);
    assertThat(row)
        .containsEntry("status", "DELETED")
        .containsEntry("email", null)
        .containsEntry("email_normalized", null)
        .containsEntry("email_verified", false)
        .containsEntry("email_claims_iat", null)
        .containsEntry("email_claims_conflicted", false)
        .containsEntry("deletion_email_confirmed", false)
        .containsEntry("display_name", null);
    assertThat(row.get("deleted_at")).isNotNull();
    assertThat(row.get("deletion_requested_at")).isNotNull();
  }

  private Map<String, Object> userRow(ConsoleUser user) {
    return jdbc.queryForMap(
        "SELECT status, email, email_normalized, email_verified, email_claims_iat,"
            + " email_claims_conflicted, deletion_email_confirmed, display_name,"
            + " deletion_requested_at, deleted_at FROM users WHERE id = ?",
        user.id());
  }

  private int openInvitationsTo(String email) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM organization_invitations WHERE email_normalized = lower(?)"
            + " AND accepted_at IS NULL AND revoked_at IS NULL",
        Integer.class,
        email);
  }

  private String type(HttpResponse<String> response) {
    return mapper.readTree(response.body()).path("type").asString();
  }

  private String detail(HttpResponse<String> response) {
    return mapper.readTree(response.body()).path("detail").asString();
  }

  private static List<String> sorted(UUID... ids) {
    return Arrays.stream(ids).sorted().map(UUID::toString).toList();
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

  /** True while another backend waits for a row lock in a statement matching {@code pattern}. */
  private boolean waiting(String pattern) {
    return jdbc.queryForObject(
            """
            SELECT count(*) FROM pg_stat_activity
            WHERE datname = current_database() AND pid <> pg_backend_pid()
              AND wait_event_type = 'Lock' AND query LIKE ?
            """,
            Integer.class,
            pattern)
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
