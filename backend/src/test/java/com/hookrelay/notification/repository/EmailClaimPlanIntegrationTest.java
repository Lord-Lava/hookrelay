package com.hookrelay.notification.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.repository.AbstractDeliveryIntegrationTest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Plan gates of the email queue's hot statements ({@code docs/EMAIL_PLAN.md} Section 18, E5): on
 * 20,000 rows, mostly terminal, the claim walks the partial index {@code idx_email_messages_due} in
 * its own order without a sort and without a sequential scan, and the budget count reads only the
 * partial indexes of sent and sending rows. Both a custom and a generic plan are checked.
 */
class EmailClaimPlanIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final Pattern NAMED_PARAMETER = Pattern.compile("(?<!:):([a-zA-Z][a-zA-Z0-9]*)");

  @BeforeEach
  void seedRows() {
    // 19,000 sent rows spread over 60 days, 600 due waiting rows of the four priorities and 400
    // rows waiting for a retry later
    jdbc.update(
        """
        INSERT INTO email_messages (id, kind, template_version, organization_id, recipient_address,
            subject_type, subject_id, dedupe_key, priority, state, available_at, expires_at,
            provider, provider_message_id, created_at, sent_at, terminal_at)
        SELECT gen_random_uuid(), 'API_KEY_CREATED', 1, ?, 'plan@example.com', 'API_KEY',
            gen_random_uuid(), 'SENT:' || g, 1, 'SENT', t.moment, t.moment + interval '23 hours',
            'resend', 'id-' || g, t.moment, t.moment, t.moment
        FROM generate_series(1, 19000) g
        CROSS JOIN LATERAL (
            SELECT timestamptz '2026-12-14 10:00:00+00' - interval '60 days'
                + g * interval '4 minutes' AS moment) t
        """,
        organizationId);
    jdbc.update(
        """
        INSERT INTO email_messages (id, kind, template_version, organization_id, recipient_address,
            subject_type, subject_id, dedupe_key, priority, state, content_ciphertext,
            content_nonce, content_key_version, available_at, expires_at, created_at)
        SELECT gen_random_uuid(), 'API_KEY_CREATED', 1, ?, 'plan@example.com', 'API_KEY',
            gen_random_uuid(), 'WAIT:' || g, 1 + g % 4,
            CASE WHEN g <= 600 THEN 'PENDING' ELSE 'RETRY_SCHEDULED' END,
            '\\x00'::bytea, decode('000000000000000000000000', 'hex'), 'v1',
            CASE WHEN g <= 600 THEN timestamptz '2026-12-14 10:00:00+00' - g * interval '1 second'
                 ELSE timestamptz '2026-12-14 10:00:00+00' + g * interval '1 minute' END,
            timestamptz '2026-12-15 08:00:00+00', timestamptz '2026-12-14 09:00:00+00'
        FROM generate_series(1, 1000) g
        """,
        organizationId);
    // 50 due retries whose earlier request may have been accepted (the claim's reserved part)
    jdbc.update(
        """
        UPDATE email_messages SET state = 'RETRY_SCHEDULED', outcome_unknown = true, attempts = 1,
            retry_step = 1
        WHERE dedupe_key IN (SELECT 'WAIT:' || g FROM generate_series(1, 50) g)
        """);
    jdbc.execute("ANALYZE email_messages");
  }

  @ParameterizedTest(name = "plan_cache_mode={0}, reserved={1}")
  @CsvSource({
    "force_custom_plan, false, idx_email_messages_due",
    "force_generic_plan, false, idx_email_messages_due",
    "force_custom_plan, true, idx_email_messages_waiting_outcome_unknown",
    "force_generic_plan, true, idx_email_messages_waiting_outcome_unknown"
  })
  void givenMostlyTerminalRows_whenExplainClaim_thenItsIndexInItsOwnOrderWithoutSortOrSeqScan(
      String planCacheMode, boolean reserved, String index) throws SQLException {
    // When: either part of the claim of three rows, as the loop issues it (rolled back)
    JsonNode plan =
        explain(
            EmailMessageRepository.claimStatement(reserved),
            planCacheMode,
            new String[][] {
              {"now", "timestamptz", "'2026-12-14 10:00:00+00'"},
              {"lockedUntil", "timestamptz", "'2026-12-14 10:02:00+00'"},
              {"owner", "text", "'worker-a'"},
              {"limit", "integer", "3"}
            });

    // Then
    List<JsonNode> nodes = nodes(plan);
    assertThat(nodes).as(summary(nodes)).anyMatch(n -> usesIndex(n, index));
    assertThat(nodes)
        .as(summary(nodes))
        .noneMatch(n -> n.path("Node Type").asString().equals("Sort"));
    assertThat(nodes).as(summary(nodes)).noneMatch(n -> isSeqScanOfEmailMessages(n));
  }

  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenMostlyTerminalRows_whenExplainBudgetCount_thenOnlyTheSentAndSendingIndexes(
      String planCacheMode) throws SQLException {
    // When: the budget of a day and of the 31-day window before it
    JsonNode plan =
        explain(
            EmailMessageRepository.budgetUseStatement(),
            planCacheMode,
            new String[][] {
              {"dayStart", "timestamptz", "'2026-12-14 00:00:00+00'"},
              {"windowStart", "timestamptz", "'2026-11-13 10:00:00+00'"}
            });

    // Then: the counts come from the partial indexes, never from a scan of the table
    List<JsonNode> nodes = nodes(plan);
    assertThat(nodes).anyMatch(n -> usesIndex(n, "idx_email_messages_sent"));
    assertThat(nodes).anyMatch(n -> usesIndex(n, "idx_email_messages_outcome_unknown"));
    assertThat(nodes).anyMatch(n -> usesIndex(n, "idx_email_messages_waiting_outcome_unknown"));
    assertThat(nodes).anyMatch(n -> usesIndex(n, "idx_email_messages_sending"));
    assertThat(nodes).noneMatch(n -> isSeqScanOfEmailMessages(n));
  }

  // ==================== HELPERS ====================

  /**
   * Plans {@code statement} (named parameters, converted to positional ones) under {@code
   * planCacheMode} with the literal arguments, inside a transaction that is rolled back, and
   * returns the plan with its execution statistics.
   */
  private JsonNode explain(String statement, String planCacheMode, String[][] parameters)
      throws SQLException {
    List<String> order = new ArrayList<>();
    Matcher matcher = NAMED_PARAMETER.matcher(statement);
    StringBuilder positional = new StringBuilder();
    while (matcher.find()) {
      String name = matcher.group(1);
      int position = order.indexOf(name) + 1;
      if (position == 0) {
        order.add(name);
        position = order.size();
      }
      matcher.appendReplacement(positional, Matcher.quoteReplacement("$" + position));
    }
    matcher.appendTail(positional);
    List<String> types = new ArrayList<>();
    List<String> arguments = new ArrayList<>();
    for (String name : order) {
      for (String[] parameter : parameters) {
        if (parameter[0].equals(name)) {
          types.add(parameter[1]);
          arguments.add(parameter[2]);
        }
      }
    }
    assertThat(types).as("every parameter of the statement is given").hasSize(order.size());
    String planJson;
    try (Connection connection = source.getConnection();
        Statement sql = connection.createStatement()) {
      connection.setAutoCommit(false);
      sql.execute("PREPARE email_plan(" + String.join(", ", types) + ") AS " + positional);
      sql.execute("SET LOCAL plan_cache_mode = " + planCacheMode);
      try (ResultSet plan =
          sql.executeQuery(
              "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE email_plan("
                  + String.join(", ", arguments)
                  + ")")) {
        assertThat(plan.next()).isTrue();
        planJson = plan.getString(1);
      } finally {
        connection.rollback();
      }
    }
    return JsonMapper.builder().build().readTree(planJson).get(0);
  }

  private static List<JsonNode> nodes(JsonNode explain) {
    List<JsonNode> nodes = new ArrayList<>();
    collect(explain.path("Plan"), nodes);
    return nodes;
  }

  private static void collect(JsonNode node, List<JsonNode> into) {
    into.add(node);
    for (JsonNode child : node.path("Plans")) {
      collect(child, into);
    }
  }

  private static String summary(List<JsonNode> nodes) {
    return nodes.stream()
        .map(n ->
            n.path("Node Type").asString()
                + " "
                + n.path("Relation Name").asString()
                + " "
                + n.path("Index Name").asString())
        .toList()
        .toString();
  }

  private static boolean usesIndex(JsonNode node, String index) {
    return index.equals(node.path("Index Name").asString());
  }

  private static boolean isSeqScanOfEmailMessages(JsonNode node) {
    return node.path("Node Type").asString().equals("Seq Scan")
        && node.path("Relation Name").asString().equals("email_messages");
  }
}
