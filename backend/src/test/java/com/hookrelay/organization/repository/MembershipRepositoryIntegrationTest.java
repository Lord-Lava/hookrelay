package com.hookrelay.organization.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.console.Role;
import com.hookrelay.organization.repository.MembershipRepository.ProjectMembership;
import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.concurrency.Races.Outcome;
import com.hookrelay.testsupport.spring.AbstractHookRelayIntegrationTest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The database's own guards of step A.3 ({@code docs/AUTH_PLAN.md} E, J; ADR-030, ADR-031), proven
 * with plain SQL on real PostgreSQL so that no application lock helps:
 *
 * <ul>
 *   <li>the deferred last-owner trigger {@code ck_organization_has_owner}: a demotion, a removal or
 *       a move of an active organization's last owner fails at commit with SQLSTATE 23514, an
 *       ownership transfer inside one transaction commits, a deactivated organization may lose its
 *       owners, and two transactions that each demote one of two owners cannot both commit (the
 *       trigger's own organization lock prevents the write skew);
 *   <li>the composite foreign key that keeps an audit row's project inside its organization;
 *   <li>the append-only trigger of {@code organization_audit_events}: UPDATE and DELETE fail unless
 *       the transaction set {@code hookrelay.audit_purge}.
 * </ul>
 */
class MembershipRepositoryIntegrationTest extends AbstractHookRelayIntegrationTest {

  private static final String CHECK_VIOLATION = "23514";
  private static final String FOREIGN_KEY_VIOLATION = "23503";
  private static final String INSUFFICIENT_PRIVILEGE = "42501";
  private static final String LAST_OWNER = "ck_organization_has_owner";
  private static final int RACE_ROUNDS = 20;

  @Autowired private JdbcTemplate jdbc;
  @Autowired private DataSource dataSource;
  @Autowired private PlatformTransactionManager transactionManager;

  @AfterEach
  void cleanUp() {
    jdbc.execute("TRUNCATE users, organizations CASCADE");
  }

  // ==================== LAST-OWNER TRIGGER ====================

  @Test
  void givenLastOwnerDemotedInSql_whenCommitted_thenCheckViolation() throws Exception {
    // Given: an active organization with one owner and a developer
    UUID owner = user();
    UUID developer = user();
    UUID organization = organization();
    member(organization, owner, "owner");
    member(organization, developer, "developer");

    // When: plain SQL demotes the owner; the statement itself succeeds (the check is deferred)
    SQLException failure;
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      assertThat(
              update(
                  connection,
                  "UPDATE organization_memberships SET role = 'admin'"
                      + " WHERE organization_id = ? AND user_id = ?",
                  organization,
                  owner))
          .isEqualTo(1);
      failure = commitFailure(connection);
    }

    // Then: the commit is refused by the named constraint; nothing changed
    assertLastOwnerViolation(failure);
    assertThat(role(organization, owner)).isEqualTo("owner");
  }

  @Test
  void givenLastOwnerDeletedInSql_whenCommitted_thenCheckViolation() throws Exception {
    // Given
    UUID owner = user();
    UUID organization = organization();
    member(organization, owner, "owner");

    // When
    SQLException failure;
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      update(
          connection,
          "DELETE FROM organization_memberships WHERE organization_id = ? AND user_id = ?",
          organization,
          owner);
      failure = commitFailure(connection);
    }

    // Then
    assertLastOwnerViolation(failure);
    assertThat(role(organization, owner)).isEqualTo("owner");
  }

  @Test
  void givenSoleOwner_whenMovedToAnotherOrganizationInSql_thenCommitRejected() throws Exception {
    // Given: the sole owner of a source organization and an active destination with an owner
    UUID owner = user();
    UUID destinationOwner = user();
    UUID source = organization();
    UUID destination = organization();
    member(source, owner, "owner");
    member(destination, destinationOwner, "owner");

    // When: only organization_id changes, not the role
    SQLException failure;
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      assertThat(
              update(
                  connection,
                  "UPDATE organization_memberships SET organization_id = ?"
                      + " WHERE organization_id = ? AND user_id = ?",
                  destination,
                  source,
                  owner))
          .isEqualTo(1);
      failure = commitFailure(connection);
    }

    // Then: the source would have no owner; the source membership and the destination are
    // unchanged
    assertLastOwnerViolation(failure);
    assertThat(role(source, owner)).isEqualTo("owner");
    assertThat(role(destination, owner)).isNull();
    assertThat(
            jdbc.queryForList(
                "SELECT user_id FROM organization_memberships WHERE organization_id = ?",
                UUID.class,
                destination))
        .containsExactly(destinationOwner);
  }

  @Test
  void givenOwnershipTransferInOneTransaction_whenCommitted_thenSucceeds() throws Exception {
    // Given
    UUID owner = user();
    UUID admin = user();
    UUID organization = organization();
    member(organization, owner, "owner");
    member(organization, admin, "admin");

    // When: the owner is demoted first and the admin promoted afterwards, in one transaction
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      update(
          connection,
          "UPDATE organization_memberships SET role = 'developer'"
              + " WHERE organization_id = ? AND user_id = ?",
          organization,
          owner);
      update(
          connection,
          "UPDATE organization_memberships SET role = 'owner'"
              + " WHERE organization_id = ? AND user_id = ?",
          organization,
          admin);
      connection.commit();
    }

    // Then: the deferred check sees the state at commit
    assertThat(role(organization, owner)).isEqualTo("developer");
    assertThat(role(organization, admin)).isEqualTo("owner");
  }

  @Test
  void givenDeactivatedOrganization_whenLastOwnerRemoved_thenAllowed() throws Exception {
    // Given
    UUID owner = user();
    UUID organization = organization();
    member(organization, owner, "owner");
    jdbc.update("UPDATE organizations SET deactivated_at = now() WHERE id = ?", organization);

    // When
    try (Connection connection = dataSource.getConnection()) {
      connection.setAutoCommit(false);
      update(
          connection,
          "DELETE FROM organization_memberships WHERE organization_id = ? AND user_id = ?",
          organization,
          owner);
      connection.commit();
    }

    // Then
    assertThat(role(organization, owner)).isNull();
  }

  @Test
  void givenTwoOwnersBothDemotedConcurrently_whenCommitted_thenExactlyOneSucceeds()
      throws Exception {
    for (int round = 0; round < RACE_ROUNDS; round++) {
      // Given: two owners; each transaction demotes a different one with plain SQL and no
      // explicit organization lock, so only the trigger can stop the second
      UUID organization = organization();
      List<UUID> owners = List.of(user(), user());
      for (UUID owner : owners) {
        member(organization, owner, "owner");
      }
      CyclicBarrier atCommit = new CyclicBarrier(2);
      AtomicInteger next = new AtomicInteger();

      // When: both reach COMMIT together
      List<Outcome<String>> outcomes =
          Races.raceOutcomes(
              2,
              () -> {
                UUID owner = owners.get(next.getAndIncrement());
                try (Connection connection = dataSource.getConnection()) {
                  connection.setAutoCommit(false);
                  update(
                      connection,
                      "UPDATE organization_memberships SET role = 'admin'"
                          + " WHERE organization_id = ? AND user_id = ?",
                      organization,
                      owner);
                  atCommit.await(Races.TIMEOUT_SECONDS, TimeUnit.SECONDS);
                  try {
                    connection.commit();
                    return "committed";
                  } catch (SQLException refused) {
                    connection.rollback();
                    throw refused;
                  }
                }
              });

      // Then: exactly one commit; the other is refused by ck_organization_has_owner
      List<Outcome<String>> committed =
          outcomes.stream().filter(outcome -> outcome instanceof Outcome.Success<String>).toList();
      List<Outcome<String>> refused =
          outcomes.stream().filter(outcome -> outcome instanceof Outcome.Failure<String>).toList();
      assertThat(committed).as("round %s commits", round).hasSize(1);
      assertThat(refused).as("round %s refusals", round).hasSize(1);
      assertThat(((Outcome.Failure<String>) refused.getFirst()).error())
          .isInstanceOfSatisfying(SQLException.class, this::assertLastOwnerViolation);
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM organization_memberships"
                      + " WHERE organization_id = ? AND role = 'owner'",
                  Integer.class,
                  organization))
          .as("round %s owners", round)
          .isEqualTo(1);
    }
  }

  @Test
  void
      givenLastOwnerDemotedThroughBootTransactionManager_whenCommitted_thenDataIntegrityViolation() {
    // Given: the transaction manager the application's @Transactional services use
    UUID owner = user();
    UUID organization = organization();
    member(organization, owner, "owner");
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);

    // When / Then: the commit-time error is translated to a DataIntegrityViolationException whose
    // cause carries SQLSTATE 23514 and the constraint name (ApiExceptionHandler maps it to 409)
    assertThatThrownBy(() ->
            transaction.executeWithoutResult(status ->
                jdbc.update(
                    "UPDATE organization_memberships SET role = 'viewer'"
                        + " WHERE organization_id = ? AND user_id = ?",
                    organization,
                    owner)))
        .isInstanceOf(DataIntegrityViolationException.class)
        .satisfies(failure -> assertLastOwnerViolation(sqlCause(failure)));
    assertThat(role(organization, owner)).isEqualTo("owner");
  }

  // ==================== ACCESS LOOKUPS (THE ONE SQL PATH OF AUTHORIZATION) ====================

  @Test
  void givenMembershipsAndDeactivation_whenFindActiveRole_thenOnlyTheUsersOwnActiveMembership() {
    // Given: a member of one organization, another organization, and a deactivated one
    MembershipRepository memberships = new MembershipRepository(jdbc);
    UUID member = user();
    UUID stranger = user();
    UUID organization = organization();
    UUID other = organization();
    UUID deactivated = organization();
    member(organization, member, "developer");
    member(other, stranger, "owner");
    member(deactivated, member, "owner");
    jdbc.update("UPDATE organizations SET deactivated_at = now() WHERE id = ?", deactivated);

    // When / Then: the selector is honoured only through the user's own membership
    assertThat(memberships.findActiveRole(organization, member)).contains(Role.DEVELOPER);
    assertThat(memberships.findActiveRole(other, member)).isEmpty();
    assertThat(memberships.findActiveRole(organization, stranger)).isEmpty();
    assertThat(memberships.findActiveRole(deactivated, member)).isEmpty();
    assertThat(memberships.findActiveRole(UUID.randomUUID(), member)).isEmpty();
  }

  @Test
  void givenProjects_whenFindProjectAccess_thenOnlyProjectsOfTheUsersActiveOrganizations() {
    // Given
    MembershipRepository memberships = new MembershipRepository(jdbc);
    UUID member = user();
    UUID organization = organization();
    UUID other = organization();
    member(organization, member, "viewer");
    member(other, user(), "owner");
    UUID ownProject = project(organization);
    UUID foreignProject = project(other);

    // When / Then: the project's organization and the member's role, from the database
    assertThat(memberships.findProjectAccess(ownProject, member))
        .contains(new ProjectMembership(organization, ownProject, Role.VIEWER));
    assertThat(memberships.findProjectAccess(foreignProject, member)).isEmpty();
    assertThat(memberships.findProjectAccess(UUID.randomUUID(), member)).isEmpty();
    jdbc.update("UPDATE organizations SET deactivated_at = now() WHERE id = ?", organization);
    assertThat(memberships.findProjectAccess(ownProject, member)).isEmpty();
  }

  // ==================== AUDIT TABLE ====================

  @Test
  void givenAuditRowForProjectOfOtherOrganization_whenInserted_thenForeignKeyViolation() {
    // Given: a project of another organization
    UUID organization = organization();
    UUID other = organization();
    UUID foreignProject = project(other);
    UUID ownProject = project(organization);

    // When / Then: the composite key (organization_id, project_id) refuses it
    assertThatThrownBy(() -> audit(organization, foreignProject))
        .isInstanceOf(DataIntegrityViolationException.class)
        .satisfies(failure -> {
          SQLException cause = sqlCause(failure);
          assertThat(cause.getSQLState()).isEqualTo(FOREIGN_KEY_VIOLATION);
          assertThat(cause.getMessage()).contains("fk_org_audit_project");
        });
    // Then: its own project and no project are accepted
    audit(organization, ownProject);
    audit(organization, null);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM organization_audit_events WHERE organization_id = ?",
                Integer.class,
                organization))
        .isEqualTo(2);
  }

  @Test
  void givenAuditRow_whenUpdated_thenRejected() {
    // Given
    UUID organization = organization();
    UUID row = audit(organization, null);

    // When / Then
    assertThatThrownBy(() ->
            jdbc.update(
                "UPDATE organization_audit_events SET action = 'ORGANIZATION_DEACTIVATED'"
                    + " WHERE id = ?",
                row))
        .satisfies(failure -> {
          SQLException cause = sqlCause(failure);
          assertThat(cause.getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE);
          assertThat(cause.getMessage()).contains("organization_audit_events is append-only");
        });
    assertThat(action(row)).isEqualTo("ORGANIZATION_RENAMED");
  }

  @Test
  void givenAuditRow_whenUpdatedWithPurgeSetting_thenRejected() {
    // Given: even the purge setting never allows an UPDATE
    UUID organization = organization();
    UUID row = audit(organization, null);
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);

    // When / Then
    assertThatThrownBy(() ->
            transaction.executeWithoutResult(status -> {
              jdbc.execute("SET LOCAL hookrelay.audit_purge = 'on'");
              jdbc.update(
                  "UPDATE organization_audit_events SET details = '{}'::jsonb WHERE id = ?", row);
            }))
        .satisfies(failure ->
            assertThat(sqlCause(failure).getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    assertThat(action(row)).isEqualTo("ORGANIZATION_RENAMED");
  }

  @Test
  void givenAuditRow_whenDeletedWithoutPurgeSetting_thenRejected() {
    // Given
    UUID organization = organization();
    UUID row = audit(organization, null);

    // When / Then
    assertThatThrownBy(() -> jdbc.update("DELETE FROM organization_audit_events WHERE id = ?", row))
        .satisfies(failure ->
            assertThat(sqlCause(failure).getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    assertThat(action(row)).isEqualTo("ORGANIZATION_RENAMED");
  }

  @Test
  void givenAuditRow_whenDeletedWithPurgeSetting_thenDeleted() {
    // Given
    UUID organization = organization();
    UUID row = audit(organization, null);
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);

    // When: the retention purge's way, SET LOCAL in the deleting transaction
    Integer deleted =
        transaction.execute(status -> {
          jdbc.execute("SET LOCAL hookrelay.audit_purge = 'on'");
          return jdbc.update("DELETE FROM organization_audit_events WHERE id = ?", row);
        });

    // Then: deleted, and the setting ended with that transaction
    assertThat(deleted).isEqualTo(1);
    UUID next = audit(organization, null);
    assertThatThrownBy(
            () -> jdbc.update("DELETE FROM organization_audit_events WHERE id = ?", next))
        .satisfies(failure ->
            assertThat(sqlCause(failure).getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE));
  }

  // ==================== HELPERS ====================

  private void assertLastOwnerViolation(SQLException failure) {
    assertThat((Throwable) failure).as("commit failure").isNotNull();
    assertThat(failure.getSQLState()).isEqualTo(CHECK_VIOLATION);
    assertThat(failure.getMessage()).contains(LAST_OWNER);
  }

  /** Commits and returns the refusal, or null when the commit succeeded. */
  private static SQLException commitFailure(Connection connection) throws SQLException {
    try {
      connection.commit();
      return null;
    } catch (SQLException refused) {
      connection.rollback();
      return refused;
    }
  }

  private static SQLException sqlCause(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql) {
        return sql;
      }
    }
    throw new AssertionError("No SQLException in the cause chain", failure);
  }

  private static int update(Connection connection, String sql, Object... parameters)
      throws SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      for (int index = 0; index < parameters.length; index++) {
        statement.setObject(index + 1, parameters[index]);
      }
      return statement.executeUpdate();
    }
  }

  private UUID user() {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO users (id, subject) VALUES (?, ?)", id, id.toString());
    return id;
  }

  private UUID organization() {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO organizations (id, name) VALUES (?, 'trigger test')", id);
    return id;
  }

  private UUID project(UUID organization) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO projects (id, organization_id, name, environment)"
            + " VALUES (?, ?, ?, 'development')",
        id,
        organization,
        "project " + id);
    return id;
  }

  private void member(UUID organization, UUID user, String role) {
    jdbc.update(
        "INSERT INTO organization_memberships (organization_id, user_id, role) VALUES (?, ?, ?)",
        organization,
        user,
        role);
  }

  private UUID audit(UUID organization, UUID project) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO organization_audit_events (id, organization_id, project_id, actor_type,"
            + " action, target_type) VALUES (?, ?, ?, 'SYSTEM', 'ORGANIZATION_RENAMED',"
            + " 'ORGANIZATION')",
        id,
        organization,
        project);
    return id;
  }

  private String role(UUID organization, UUID user) {
    return jdbc
        .queryForList(
            "SELECT role FROM organization_memberships WHERE organization_id = ? AND user_id = ?",
            String.class,
            organization,
            user)
        .stream()
        .findFirst()
        .orElse(null);
  }

  private String action(UUID row) {
    return jdbc.queryForObject(
        "SELECT action FROM organization_audit_events WHERE id = ?", String.class, row);
  }
}
