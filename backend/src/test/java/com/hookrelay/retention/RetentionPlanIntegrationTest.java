package com.hookrelay.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.repository.AbstractDeliveryIntegrationTest;
import com.hookrelay.delivery.repository.UsesSeededFixture;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * EXPLAIN gate for the retention job's selections (remediation step R5.2; AGENTS.md section 9:
 * indexes follow measured plans). The seed has the shapes that tempt the planner into whole-table
 * work: 20,000 events past retention with 40,000 terminal deliveries, published outbox rows and
 * fan-outs, of which the 5,000 oldest carry a young replay audit; a broker-outage backlog of 5,000
 * PENDING outbox rows and 5,000 active deliveries on recent events; 100 unreferenced deleted
 * endpoints among 300.
 *
 * <p>Each statement is prepared exactly as {@link RetentionStore} issues it and explained with
 * {@code ANALYZE} inside a rolled-back transaction, under a custom and a generic plan. The plans
 * must read the retention index of their rule in index order, probe the other tables through their
 * indexes, and never scan or hash a whole table, whether through a {@code Hash} node or a hashed
 * {@code SubPlan}. The plan JSON is written to {@code build/reports/retention-plan/} as review
 * evidence; execution time is logged, never asserted.
 *
 * <p>The seed is built once per class; every test runs on its own copy of it ({@link
 * UsesSeededFixture}), with the same rows and planner statistics, so the rejection records one test
 * adds are never seen by another.
 */
@UsesSeededFixture
class RetentionPlanIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final Logger log = LoggerFactory.getLogger(RetentionPlanIntegrationTest.class);

  private static final Path PLAN_DIRECTORY = Path.of("build", "reports", "retention-plan");
  private static final Set<String> PROBED_TABLES =
      Set.of(
          "deliveries",
          "outbox_messages",
          "event_fanouts",
          "delivery_replay_audit_events",
          "delivery_attempts",
          "delivery_cycles");

  /** Rows above which a hash input counts as whole-table work: the batches are 50 to 500 rows. */
  private static final double HASH_INPUT_LIMIT = 1000.0;

  /** A hashed subplan as expression text names it, e.g. {@code (hashed SubPlan 1).col1}. */
  private static final Pattern HASHED_SUBPLAN = Pattern.compile("hashed (SubPlan [A-Za-z0-9_]+)");

  /**
   * The indexes that serve rule R2's per-event delivery probe: V1's unique {@code (event_id,
   * endpoint_id)} and, since V25 (remediation step R7.1, ADR-023), {@code idx_deliveries_event
   * (project_id, event_id, ...)}, which the planner prefers because it matches both equality
   * columns and answers the probe from the index alone.
   */
  private static final Set<String> EVENT_PROBE_INDEXES =
      Set.of("deliveries_event_id_endpoint_id_key", "idx_deliveries_event");

  /**
   * The indexes that serve rule R4's "no delivery references this endpoint" probe: V19's {@code
   * idx_deliveries_endpoint (endpoint_id, status)} and, since V25, {@code
   * idx_deliveries_endpoint_history (project_id, endpoint_id, ...)}, preferred for the same reason.
   */
  private static final Set<String> ENDPOINT_PROBE_INDEXES =
      Set.of("idx_deliveries_endpoint", "idx_deliveries_endpoint_history");

  @BeforeEach
  void useSeededVolume() {
    useFixture("retentionvolume", this::seedVolume);
  }

  /** The seed of the class comment, then {@code ANALYZE}. */
  private void seedVolume() {
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash)
          VALUES (gen_random_uuid(), ?, 'plan', 'retentionplan', repeat('b', 64))
          """,
          project);
      jdbc.update(
          """
          INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
            signing_secret_key_version,enabled,deleted_at)
          SELECT gen_random_uuid(), ?, 'https://8.8.8.8/plan-' || g, 'synthetic-ciphertext',
            decode(repeat('00', 12), 'hex'), 'v1', g <= 200,
            CASE WHEN g > 200 THEN clock_timestamp() - interval '40 days' END
          FROM generate_series(1, 300) g
          """,
          project);
      jdbc.update(
          """
          CREATE TEMPORARY TABLE plan_events ON COMMIT DROP AS
          SELECT gen_random_uuid() AS id, g,
            clock_timestamp() - interval '40 days' + g * interval '10 milliseconds' AS created_at
          FROM generate_series(1, 20000) g
          """);
      jdbc.update(
          """
          INSERT INTO events(id,project_id,event_type,payload,request_fingerprint,created_at)
          SELECT id, ?, 'plan.created', '{}', repeat('a', 64), created_at FROM plan_events
          """,
          project);
      jdbc.update(
          """
          INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
            available_at,created_at,published_at)
          SELECT gen_random_uuid(), ?, id, 'EVENT_INGESTED', '{"schemaVersion":2}', 'PUBLISHED',
            created_at, created_at, created_at + interval '1 second'
          FROM plan_events
          """,
          project);
      jdbc.update(
          """
          INSERT INTO event_fanouts(project_id,event_id,snapshot_at,recipient_count,body_version,
            body)
          SELECT ?, id, created_at + interval '2 seconds', 2, 'v1', '\\x7b7d'::bytea
          FROM plan_events
          """,
          project);
      jdbc.update(
          """
          CREATE TEMPORARY TABLE plan_deliveries ON COMMIT DROP AS
          SELECT gen_random_uuid() AS id, ev.id AS event_id, ev.g, ev.created_at, en.id AS endpoint_id
          FROM plan_events ev
          CROSS JOIN LATERAL (
            SELECT e.id FROM endpoints e
            WHERE e.project_id = ? AND e.deleted_at IS NULL
            ORDER BY e.id OFFSET (ev.g % 199) LIMIT 2) en
          """,
          project);
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,cycle_number,cycle_attempt_count,cycle_started_at,cycle_deadline,
            policy_version,max_attempts,terminal_at,created_at,updated_at)
          SELECT id, ?, event_id, endpoint_id, 'https://8.8.8.8/plan', 'DELIVERED', 1, 0, 1,
            created_at, created_at + interval '1 day', 'v2', 8, created_at + interval '3 seconds',
            created_at, created_at
          FROM plan_deliveries
          """,
          project);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,terminal_status,terminal_at)
          SELECT ?, id, 0, created_at, created_at + interval '1 day', 'v2', 8, 'DELIVERED',
            created_at + interval '3 seconds'
          FROM plan_deliveries
          """,
          project);
      // The 5,000 oldest events carry a replay 10 days ago, younger than the 90-day audit age.
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,terminal_status,terminal_at,replay_key,replay_fingerprint,
            actor_api_key_id,reason)
          SELECT ?, d.id, 1, clock_timestamp() - interval '10 days',
            clock_timestamp() - interval '9 days', 'v2', 8, 'DELIVERED',
            clock_timestamp() - interval '10 days', 'plan-' || d.id, repeat('c', 64), k.id,
            'manual-replay'
          FROM plan_deliveries d CROSS JOIN (SELECT id FROM api_keys WHERE project_id = ?) k
          WHERE d.g <= 5000
          """,
          project,
          project);
      jdbc.update(
          """
          INSERT INTO delivery_replay_audit_events(id,project_id,delivery_id,previous_cycle_number,
            new_cycle_number,actor_api_key_id,replay_fingerprint,action,created_at)
          SELECT gen_random_uuid(), c.project_id, c.delivery_id, 0, 1, c.actor_api_key_id,
            repeat('c', 64), 'REPLAYED', c.started_at
          FROM delivery_cycles c WHERE c.project_id = ? AND c.cycle_number = 1
          """,
          project);
      // Broker-outage backlog on recent events.
      jdbc.update(
          """
          CREATE TEMPORARY TABLE plan_recent ON COMMIT DROP AS
          SELECT gen_random_uuid() AS id, g, clock_timestamp() - interval '1 hour' AS created_at
          FROM generate_series(1, 5000) g
          """);
      jdbc.update(
          """
          INSERT INTO events(id,project_id,event_type,payload,request_fingerprint,created_at)
          SELECT id, ?, 'plan.recent', '{}', repeat('a', 64), created_at FROM plan_recent
          """,
          project);
      jdbc.update(
          """
          INSERT INTO outbox_messages(id,project_id,aggregate_id,message_type,payload,status,
            available_at,created_at)
          SELECT gen_random_uuid(), ?, id, 'EVENT_INGESTED', '{"schemaVersion":2}', 'PENDING',
            created_at, created_at
          FROM plan_recent
          """,
          project);
      jdbc.update(
          """
          CREATE TEMPORARY TABLE plan_active ON COMMIT DROP AS
          SELECT gen_random_uuid() AS id, r.id AS event_id,
            (SELECT e.id FROM endpoints e WHERE e.project_id = ? AND e.deleted_at IS NULL
             ORDER BY e.id OFFSET (r.g % 200) LIMIT 1) AS endpoint_id
          FROM plan_recent r
          """,
          project);
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
            cycle_deadline,policy_version,max_attempts)
          SELECT id, ?, event_id, endpoint_id, 'https://8.8.8.8/plan', 'RETRY_SCHEDULED', 1,
            clock_timestamp() + interval '5 minutes', 0, 1, clock_timestamp() - interval '1 hour',
            clock_timestamp() + interval '20 hours', 'v2', 8
          FROM plan_active
          """,
          project);
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts)
          SELECT ?, id, 0, clock_timestamp() - interval '1 hour',
            clock_timestamp() + interval '20 hours', 'v2', 8
          FROM plan_active
          """,
          project);
    });
    jdbc.execute(
        "ANALYZE events, outbox_messages, event_fanouts, deliveries, delivery_cycles,"
            + " delivery_replay_audit_events, endpoints, endpoint_audit_events");
  }

  // ==================== PLAN SHAPE TESTS ====================

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenPublishedBacklog_whenExplainOutboxPurge_thenPurgeIndexInOrderAndFanoutProbedPerRow(
      String planCacheMode) throws SQLException, IOException {
    // When: rule R1 with the default age and a batch of 500
    JsonNode explain =
        explain(
            "outbox-" + planCacheMode,
            planCacheMode,
            RetentionStore.outboxPurgeStatement(),
            "bigint, integer",
            "86400, 500");

    // Then
    List<JsonNode> nodes = nodes(explain);
    assertThat(nodes).anyMatch(n -> isIndexScan(n, "idx_outbox_published_purge"));
    assertNoWholeTableWork(nodes);
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenBlockedAndEligibleEvents_whenExplainEventCandidates_thenAgeIndexInOrderAndPerRowProbes(
      String planCacheMode) throws SQLException, IOException {
    // When: rule R2 with the default ages and its 50-event limit
    JsonNode explain =
        explain(
            "events-" + planCacheMode,
            planCacheMode,
            RetentionStore.eventCandidateStatement(),
            "bigint, bigint, integer",
            "2592000, 7776000, 50");

    // Then: 50 eligible events found behind the 5,000 blocked ones, with index probes only
    List<JsonNode> nodes = nodes(explain);
    assertThat(explain.path("Plan").path("Actual Rows").asDouble()).isEqualTo(50.0);
    assertThat(nodes).anyMatch(n -> isIndexScan(n, "idx_events_created_at"));
    assertNoWholeTableWork(nodes);
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenSelectedEvents_whenExplainYoungReplayAuditRecheck_thenPerDeliveryAuditIndexProbes(
      String planCacheMode) throws SQLException, IOException {
    // Given: a full batch of 50 selected events, the oldest ones, which carry young replay audits
    List<String> events =
        jdbc.queryForList(
            "SELECT id::text FROM events WHERE project_id = ? AND event_type = 'plan.created'"
                + " ORDER BY created_at LIMIT 50",
            String.class,
            project);
    String eventArray = "'{" + String.join(",", events) + "}'";
    String projectArray =
        "'{" + String.join(",", events.stream().map(e -> project.toString()).toList()) + "}'";

    // When: rule R2's re-check under the delivery locks, with the default audit age
    JsonNode explain =
        explain(
            "events-replay-audit-recheck-" + planCacheMode,
            planCacheMode,
            RetentionStore.youngReplayAuditRecheckStatement(),
            "uuid[], uuid[], bigint",
            projectArray + ", " + eventArray + ", 7776000");

    // Then: all 50 found; deliveries probed per event and audit rows per delivery through an
    // index on (project_id, delivery_id, ...), nothing scanned or hashed whole
    List<JsonNode> nodes = nodes(explain);
    assertThat(explain.path("Plan").path("Actual Rows").asDouble()).isEqualTo(50.0);
    assertDeliveriesOnlyProbedBy(nodes, EVENT_PROBE_INDEXES, "event_id = x.event_id");
    assertThat(nodes)
        .filteredOn(n -> n.path("Relation Name").asString().equals("delivery_replay_audit_events"))
        .isNotEmpty()
        .allSatisfy(n -> assertThat(n.path("Node Type").asString()).startsWith("Index"));
    assertNoWholeTableWork(nodes);
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenDeletedEndpoints_whenExplainEndpointCandidates_thenDeletedIndexAndDeliveryProbes(
      String planCacheMode) throws SQLException, IOException {
    // When: rule R4 with the default age and a batch of 500
    JsonNode explain =
        explain(
            "endpoints-" + planCacheMode,
            planCacheMode,
            RetentionStore.endpointCandidateStatement(),
            "bigint, integer",
            "2592000, 500");

    // Then: the 100 unreferenced deleted endpoints, each probed through an endpoint index of
    // deliveries
    List<JsonNode> nodes = nodes(explain);
    assertThat(explain.path("Plan").path("Actual Rows").asDouble()).isEqualTo(100.0);
    assertThat(nodes).anyMatch(n -> isIndexScan(n, "idx_endpoints_deleted"));
    assertDeliveriesOnlyProbedBy(nodes, ENDPOINT_PROBE_INDEXES, "endpoint_id = e.id");
    assertNoWholeTableWork(nodes);
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenRejectionRecords_whenExplainFanoutRejectionPurge_thenAgeIndexInOrder(
      String planCacheMode) throws SQLException, IOException {
    // Given: 20,000 fan-out rejection records, half of them past the 30-day age (rule R7)
    jdbc.update(
        """
        INSERT INTO fanout_rejections(id,project_id,message_id,reason,body_bytes,redelivered,
          consumer_instance,rejected_at)
        SELECT gen_random_uuid(), ?, 'plan-' || g, 'MALFORMED', 8, false, 'plan-host',
          clock_timestamp() - CASE WHEN g % 2 = 0 THEN interval '40 days' ELSE interval '10 days'
          END + g * interval '10 milliseconds'
        FROM generate_series(1, 20000) g
        """,
        project);
    jdbc.execute("ANALYZE fanout_rejections");

    // When: rule R7 with the default age and a batch of 500
    JsonNode explain =
        explain(
            "fanout-rejections-" + planCacheMode,
            planCacheMode,
            RetentionStore.fanoutRejectionPurgeStatement(),
            "bigint, integer",
            "2592000, 500");

    // Then: the selection walks idx_fanout_rejections_time and stops at its limit
    List<JsonNode> nodes = nodes(explain);
    assertThat(nodes).anyMatch(n -> isIndexScan(n, "idx_fanout_rejections_time"));
    assertThat(nodes)
        .filteredOn(n -> n.path("Node Type").asString().equals("Seq Scan"))
        .noneMatch(n -> n.path("Relation Name").asString().equals("fanout_rejections"));
    assertNoWholeTableWork(nodes);
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenOrganizationAuditRows_whenExplainOrganizationAuditPurge_thenAgeIndexInOrder(
      String planCacheMode) throws SQLException, IOException {
    // Given: 20,000 organization audit rows, half of them past the 400-day age (rule R8, step A.3)
    jdbc.update(
        """
        INSERT INTO organization_audit_events(id,organization_id,actor_type,action,target_type,
          created_at)
        SELECT gen_random_uuid(), ?, 'SYSTEM', 'ORGANIZATION_RENAMED', 'ORGANIZATION',
          clock_timestamp() - CASE WHEN g % 2 = 0 THEN interval '500 days' ELSE interval '10 days'
          END + g * interval '10 milliseconds'
        FROM generate_series(1, 20000) g
        """,
        organizationId);
    jdbc.execute("ANALYZE organization_audit_events");

    // When: rule R8 with the default age and a batch of 500, in the purge's own transaction
    JsonNode explain =
        explain(
            "organization-audit-" + planCacheMode,
            planCacheMode,
            RetentionStore.organizationAuditPurgeStatement(),
            "bigint, integer",
            "34560000, 500",
            List.of("hookrelay.audit_purge = 'on'"));

    // Then: the selection walks idx_org_audit_created and stops at its limit
    List<JsonNode> nodes = nodes(explain);
    assertThat(nodes).anyMatch(n -> isIndexScan(n, "idx_org_audit_created"));
    assertThat(nodes)
        .filteredOn(n -> n.path("Node Type").asString().equals("Seq Scan"))
        .noneMatch(n -> n.path("Relation Name").asString().equals("organization_audit_events"));
    assertNoWholeTableWork(nodes);
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenOrganizationInvitations_whenExplainClosedInvitationPurge_thenClosedIndexInOrder(
      String planCacheMode) throws SQLException, IOException {
    // Given: 20,000 invitations (rule R9, step A.4): half created 60 days ago (accepted, revoked or
    // expired long since), half created 3 days ago (accepted, revoked or pending)
    UUID user = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO users(id,subject,email,email_normalized,email_verified)"
            + " VALUES (?,?,'plan@example.com','plan@example.com',true)",
        user,
        user.toString());
    jdbc.update(
        """
        INSERT INTO organization_invitations(id,organization_id,email_normalized,role,token_hash,
          created_by_user_id,created_at,expires_at,accepted_at,accepted_by_user_id,revoked_at,
          revoked_by_user_id)
        SELECT gen_random_uuid(), ?, 'p' || g || '@example.com', 'viewer',
          md5(g::text) || md5((-g)::text), ?, t.created, t.created + interval '7 days',
          CASE WHEN g % 4 = 0 THEN t.created + interval '1 day' END,
          CASE WHEN g % 4 = 0 THEN ?::uuid END,
          CASE WHEN g % 4 = 1 THEN t.created + interval '1 day' END,
          CASE WHEN g % 4 = 1 THEN ?::uuid END
        FROM generate_series(1, 20000) g
        CROSS JOIN LATERAL (
          SELECT clock_timestamp() - CASE WHEN g % 8 < 4 THEN interval '60 days'
            ELSE interval '3 days' END + g * interval '10 milliseconds' AS created) t
        """,
        organizationId, user, user, user);
    jdbc.execute("ANALYZE organization_invitations");

    // When: rule R9 with its 30-day age and a batch of 500
    JsonNode explain =
        explain(
            "closed-invitations-" + planCacheMode,
            planCacheMode,
            RetentionStore.closedInvitationPurgeStatement(),
            "bigint, integer",
            "2592000, 500");

    // Then: the selection walks idx_invitations_closed and stops at its limit
    List<JsonNode> nodes = nodes(explain);
    assertThat(nodes).anyMatch(n -> isIndexScan(n, "idx_invitations_closed"));
    assertThat(nodes)
        .filteredOn(n -> n.path("Node Type").asString().equals("Seq Scan"))
        .noneMatch(n -> n.path("Relation Name").asString().equals("organization_invitations"));
    assertNoWholeTableWork(nodes);
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenEmailMessages_whenExplainEmailPurge_thenTerminalIndexInOrder(String planCacheMode)
      throws SQLException, IOException {
    // Given: 20,000 email rows (rule R11, docs/EMAIL_PLAN.md Section 14.1): half terminal 60 days
    // ago, a quarter terminal 3 days ago, a quarter still waiting
    jdbc.update(
        """
        INSERT INTO email_messages(id, kind, template_version, organization_id, recipient_address,
          subject_type, subject_id, dedupe_key, priority, state, content_ciphertext, content_nonce,
          content_key_version, available_at, expires_at, created_at, sent_at, terminal_at)
        SELECT gen_random_uuid(), 'API_KEY_CREATED', 1, ?, 'plan@example.com', 'API_KEY',
          gen_random_uuid(), 'API_KEY_CREATED:' || g, 1,
          CASE WHEN g % 4 = 3 THEN 'PENDING' ELSE 'SENT' END,
          CASE WHEN g % 4 = 3 THEN '\\x00'::bytea END,
          CASE WHEN g % 4 = 3 THEN decode('000000000000000000000000', 'hex') END,
          CASE WHEN g % 4 = 3 THEN 'v1' END,
          t.moment, t.moment + interval '23 hours', t.moment,
          CASE WHEN g % 4 <> 3 THEN t.moment END, CASE WHEN g % 4 <> 3 THEN t.moment END
        FROM generate_series(1, 20000) g
        CROSS JOIN LATERAL (
          SELECT clock_timestamp() - CASE WHEN g % 4 < 2 THEN interval '60 days'
            ELSE interval '3 days' END + g * interval '10 milliseconds' AS moment) t
        """,
        organizationId);
    jdbc.execute("ANALYZE email_messages");

    // When: rule R11 with its 30-day age and a batch of 500
    JsonNode explain =
        explain(
            "email-messages-" + planCacheMode,
            planCacheMode,
            RetentionStore.emailMessagePurgeStatement(),
            "bigint, bigint, integer",
            "2592000, 2764800, 500");

    // Then: the selection walks idx_email_messages_terminal and stops at its limit
    List<JsonNode> nodes = nodes(explain);
    assertThat(nodes).anyMatch(n -> isIndexScan(n, "idx_email_messages_terminal"));
    assertThat(nodes)
        .filteredOn(n -> n.path("Node Type").asString().equals("Seq Scan"))
        .noneMatch(n -> n.path("Relation Name").asString().equals("email_messages"));
    assertNoWholeTableWork(nodes);
  }

  // ==================== GATE SELF-TESTS ====================

  /**
   * CodeRabbit PR #32 M13: a plan can avoid both a {@code Seq Scan} and a {@code Hash} node and
   * still read a whole table, through a hashed {@code SubPlan} over a full index scan. The plan
   * below is forced into that shape (sequential scans disabled); the gate must reject it.
   */
  @Test
  void givenHashedSubplanOverFullIndexScan_whenAssertNoWholeTableWork_thenGateRejectsPlan()
      throws SQLException, IOException {
    // Given: a NOT IN that PostgreSQL hashes once, over every delivery, read through an index
    JsonNode explain =
        explain(
            "gate-hashed-subplan",
            "force_custom_plan",
            """
            SELECT e.id FROM events e
            WHERE e.id NOT IN (SELECT d.event_id FROM deliveries d)
            ORDER BY e.created_at LIMIT ?
            """,
            "integer",
            "50",
            List.of("enable_seqscan = off", "enable_bitmapscan = off"));
    List<JsonNode> nodes = nodes(explain);
    assertThat(hashedSubplanNames(nodes)).isNotEmpty();
    assertThat(nodes)
        .noneMatch(n -> n.path("Node Type").asString().equals("Seq Scan"))
        .noneMatch(n -> n.path("Node Type").asString().equals("Hash"));

    // When / Then: the hashed subplan's input is the whole deliveries table
    assertThatThrownBy(() -> assertNoWholeTableWork(nodes))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("input of hashed SubPlan");
  }

  // ==================== HELPERS ====================

  /**
   * Prepares {@code statement} (its JDBC placeholders become {@code $1...}) and explains one
   * execution with {@code arguments} under {@code planCacheMode}, in a transaction that is rolled
   * back.
   */
  private JsonNode explain(
      String name, String planCacheMode, String statement, String types, String arguments)
      throws SQLException, IOException {
    return explain(name, planCacheMode, statement, types, arguments, List.of());
  }

  /** As above, with {@code localSettings} ({@code SET LOCAL} assignments) applied first. */
  private JsonNode explain(
      String name,
      String planCacheMode,
      String statement,
      String types,
      String arguments,
      List<String> localSettings)
      throws SQLException, IOException {
    String prepared = statement;
    for (int parameter = 1; prepared.contains("?"); parameter++) {
      prepared = prepared.replaceFirst("\\?", "\\$" + parameter);
    }
    String planJson;
    try (Connection connection = source.getConnection();
        Statement sql = connection.createStatement()) {
      connection.setAutoCommit(false);
      sql.execute("PREPARE retention_plan(" + types + ") AS " + prepared);
      sql.execute("SET LOCAL plan_cache_mode = " + planCacheMode);
      for (String setting : localSettings) {
        sql.execute("SET LOCAL " + setting);
      }
      try (ResultSet plan =
          sql.executeQuery(
              "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE retention_plan("
                  + arguments
                  + ")")) {
        assertThat(plan.next()).isTrue();
        planJson = plan.getString(1);
      } finally {
        connection.rollback();
      }
    }
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve(name + ".json"), planJson);
    JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
    log.info(
        "retention plan {}: execution {} ms, scans {}",
        name,
        explain.path("Execution Time").asDouble(),
        nodes(explain).stream()
            .filter(n -> n.has("Relation Name"))
            .map(n -> n.path("Node Type").asString() + " " + n.path("Relation Name").asString())
            .distinct()
            .toList());
    return explain;
  }

  /**
   * No sequential scan of a large table, and no hash built over one: neither a {@code Hash} node
   * nor a hashed {@code SubPlan} (which hashes its whole input once, so a full index scan below it
   * is whole-table work without a {@code Seq Scan} or {@code Hash} node) may read more than {@link
   * #HASH_INPUT_LIMIT} rows. Parameterized probes run as nested loops or per-row subplans and are
   * not affected; neither is the bounded sort over the selected rows.
   */
  private static void assertNoWholeTableWork(List<JsonNode> nodes) {
    assertThat(nodes)
        .filteredOn(n -> n.path("Node Type").asString().equals("Seq Scan"))
        .noneMatch(n -> PROBED_TABLES.contains(n.path("Relation Name").asString()))
        .noneMatch(n -> n.path("Relation Name").asString().equals("events"))
        .noneMatch(n -> n.path("Relation Name").asString().equals("endpoints"));
    assertThat(nodes)
        .filteredOn(n -> n.path("Node Type").asString().equals("Hash"))
        .allSatisfy(hash -> assertThat(rows(hash)).isLessThan(HASH_INPUT_LIMIT));
    Set<String> hashed = hashedSubplanNames(nodes);
    assertThat(nodes)
        .filteredOn(n -> hashed.contains(n.path("Subplan Name").asString()))
        .allSatisfy(subplan -> {
          List<JsonNode> input = new ArrayList<>();
          collect(subplan, input);
          assertThat(input)
              .as("input of hashed %s", subplan.path("Subplan Name").asString())
              .allSatisfy(n -> assertThat(rows(n)).isLessThan(HASH_INPUT_LIMIT));
        });
  }

  /** The names of the subplans that some node's expression text uses as hashed. */
  private static Set<String> hashedSubplanNames(List<JsonNode> nodes) {
    Set<String> names = new HashSet<>();
    for (JsonNode node : nodes) {
      for (var property : node.properties()) {
        if (property.getKey().equals("Plans")) {
          continue;
        }
        JsonNode value = property.getValue();
        Stream<JsonNode> texts = value.isArray() ? value.valueStream() : Stream.of(value);
        texts
            .filter(JsonNode::isString)
            .forEach(text -> {
              Matcher matcher = HASHED_SUBPLAN.matcher(text.asString());
              while (matcher.find()) {
                names.add(matcher.group(1));
              }
            });
      }
    }
    return names;
  }

  private static boolean isIndexScan(JsonNode node, String index) {
    String type = node.path("Node Type").asString();
    return (type.equals("Index Scan") || type.equals("Index Only Scan"))
        && node.path("Index Name").asString().equals(index);
  }

  /**
   * {@code deliveries} is read, and only by index probes: every node on it is an index scan of one
   * of {@code indexes} whose index condition holds {@code probeCondition}, the per-row equality.
   */
  private static void assertDeliveriesOnlyProbedBy(
      List<JsonNode> nodes, Set<String> indexes, String probeCondition) {
    assertThat(nodes)
        .filteredOn(n -> n.path("Relation Name").asString().equals("deliveries"))
        .isNotEmpty()
        .allSatisfy(n -> {
          assertThat(indexes)
              .as("index probe of deliveries: %s", n.path("Index Name").asString())
              .anyMatch(index -> isIndexScan(n, index));
          assertThat(n.path("Index Cond").asString()).contains(probeCondition);
        });
  }

  /** Rows a node handled over all its loops. */
  private static double rows(JsonNode node) {
    return node.path("Actual Rows").asDouble()
        * Math.max(1.0, node.path("Actual Loops").asDouble());
  }

  private static List<JsonNode> nodes(JsonNode explain) {
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);
    return nodes;
  }

  private static void collect(JsonNode node, List<JsonNode> nodes) {
    nodes.add(node);
    for (JsonNode child : node.path("Plans")) {
      collect(child, nodes);
    }
  }
}
