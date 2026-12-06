package com.hookrelay.delivery.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.delivery.application.DeliveryFilter;
import com.hookrelay.delivery.application.DeliveryNotFoundException;
import com.hookrelay.delivery.application.DeliveryQueryService;
import com.hookrelay.delivery.application.DeliveryQueryService.Page;
import com.hookrelay.delivery.application.InvalidCursorException;
import com.hookrelay.delivery.application.KeysetCursor;
import com.hookrelay.delivery.application.KeysetCursor.DeliveryPosition;
import com.hookrelay.delivery.application.KeysetCursor.SequencePosition;
import com.hookrelay.delivery.domain.Delivery;
import com.hookrelay.delivery.domain.DeliveryAttempt;
import com.hookrelay.delivery.domain.DeliveryCycle;
import com.hookrelay.delivery.domain.DeliveryStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The read-only delivery queries of the read API on PostgreSQL (remediation step R7.1, ADR-023;
 * audit M-29): keyset pages over {@code created_at DESC, id DESC} with the {@code limit + 1}
 * look-ahead, every filter, tenant isolation of positions and of attempt and cycle reads, strict
 * cursor decoding, and EXPLAIN gates that prove the V25 indexes serve the page statements without a
 * sort (custom and generic plans; the plan JSON is written to {@code
 * build/reports/read-api-plan/}).
 *
 * <p>The EXPLAIN gates run on copies of two fixtures seeded once per class ({@link
 * UsesSeededFixture}): the history and the history with attempts, each with the same rows and
 * planner statistics in every copy. The other tests seed their own rows in a schema of their own.
 */
class DeliveryQueryRepositoryIntegrationTest extends AbstractDeliveryIntegrationTest {

  private static final Logger log =
      LoggerFactory.getLogger(DeliveryQueryRepositoryIntegrationTest.class);

  private static final Instant NEWEST = Instant.parse("2026-12-01T12:00:00Z");
  private static final Path PLAN_DIRECTORY = Path.of("build", "reports", "read-api-plan");
  private static final DeliveryFilter NO_FILTER = new DeliveryFilter(null, null, null, null, null);

  /**
   * The indexes that find one event's deliveries: V25's, and the unique {@code (event_id,
   * endpoint_id)} of V1, which a generic plan (one row estimated per event) may pick as well.
   */
  private static final Set<String> EVENT_INDEXES =
      Set.of("idx_deliveries_event", "deliveries_event_id_endpoint_id_key");

  /**
   * The indexes that read one delivery's attempts in attempt-number order: V11's {@code
   * idx_attempts_project_delivery} and V1's unique {@code (delivery_id, attempt_number)}, which a
   * custom plan may pick, checking {@code project_id} on each row it reads (all of them: a
   * delivery's attempts belong to its project).
   */
  private static final Set<String> ATTEMPT_INDEXES =
      Set.of("idx_attempts_project_delivery", "delivery_attempts_delivery_id_attempt_number_key");

  /** A scan filter that is the tenant predicate alone, as PostgreSQL prints it. */
  private static final Pattern TENANT_FILTER = Pattern.compile("\\(project_id = [^()]+\\)");

  /** The unique indexes that find one delivery or event of a project by its id. */
  private static final Set<String> PROJECT_ID_INDEXES =
      Set.of("uq_deliveries_project_id", "deliveries_pkey", "uq_events_project_id", "events_pkey");

  /**
   * {@code ?} endpoints of a project and one queued delivery of event {@code ?} to each, all
   * created at the given time.
   */
  private static final String INSERT_FAN_OUT =
      """
      WITH en AS (
        INSERT INTO endpoints(id,project_id,url,signing_secret_ciphertext,signing_secret_nonce,
          signing_secret_key_version)
        SELECT gen_random_uuid(), ?, 'https://8.8.8.8/fan-out-' || g, 'synthetic-ciphertext',
          decode(repeat('00', 12), 'hex'), 'v1'
        FROM generate_series(1, ?::int) g
        RETURNING id, project_id
      ), d AS (
        INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
          attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
          cycle_deadline,policy_version,max_attempts,created_at,updated_at)
        SELECT gen_random_uuid(), en.project_id, ?, en.id, 'https://8.8.8.8/fan-out', 'PENDING',
          0, ?::timestamptz, 0, 0, ?::timestamptz, ?::timestamptz + interval '1 day', 'v2', 8,
          ?::timestamptz, ?::timestamptz
        FROM en
        RETURNING project_id, id, cycle_started_at, cycle_deadline
      )
      INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
        policy_version,max_attempts)
      SELECT project_id, id, 0, cycle_started_at, cycle_deadline, 'v2', 8 FROM d
      """;

  /**
   * Rows of one seed, newest first: row {@code g} has status {@code STATUSES[g % 6]} and {@code
   * created_at = newest - (g / rowsPerInstant) ms}, so {@code rowsPerInstant} rows share a time.
   */
  private static final String INSERT_DELIVERIES =
      """
      WITH seed AS (
        SELECT g, gen_random_uuid() AS id, gen_random_uuid() AS event_id,
          (ARRAY['PENDING','IN_PROGRESS','RETRY_SCHEDULED','DELIVERED','DEAD_LETTERED',
            'CANCELLED'])[1 + g % 6]::varchar AS status,
          ?::timestamptz - (g / ?::int) * interval '1 millisecond' AS created_at
        FROM generate_series(0, ?::int - 1) g
      ), ev AS (
        INSERT INTO events(id,project_id,event_type,payload,request_fingerprint,created_at)
        SELECT event_id, ?, 'read.created', '{}', repeat('a', 64), created_at FROM seed
      ), d AS (
        INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
          attempt_count,next_attempt_at,lease_owner,lease_token,lease_expires_at,cycle_number,
          cycle_attempt_count,cycle_started_at,cycle_deadline,policy_version,max_attempts,
          terminal_at,created_at,updated_at)
        SELECT id, ?, event_id, ?, 'https://8.8.8.8/read-api', status, 0,
          CASE WHEN status IN ('PENDING','RETRY_SCHEDULED') THEN created_at END,
          CASE WHEN status = 'IN_PROGRESS' THEN 'read-fixture' END,
          CASE WHEN status = 'IN_PROGRESS' THEN gen_random_uuid() END,
          CASE WHEN status = 'IN_PROGRESS' THEN created_at + interval '1 hour' END,
          0, 0, created_at, created_at + interval '1 day', 'v2', 8,
          CASE WHEN status IN ('DELIVERED','DEAD_LETTERED','CANCELLED')
            THEN created_at + interval '1 minute' END,
          created_at, created_at
        FROM seed
        RETURNING project_id, id, status, cycle_started_at, cycle_deadline, terminal_at
      )
      INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
        policy_version,max_attempts,terminal_status,terminal_at)
      SELECT project_id, id, 0, cycle_started_at, cycle_deadline, 'v2', 8,
        CASE WHEN terminal_at IS NOT NULL THEN status END, terminal_at
      FROM d
      """;

  private DeliveryQueryRepository repository;
  private DeliveryQueryService service;
  private UUID otherProject;

  @BeforeEach
  @Override
  protected void setUp() {
    super.setUp();
    if (onSeededFixture()) {
      // The plan tests bind to their copy of a seeded fixture (useHistory, useAttemptHistory)
      return;
    }
    bindQueries();
    otherProject = UUID.randomUUID();
    seedProject(otherProject, organizationId, otherProject.toString());
  }

  // ==================== KEYSET PAGING TESTS ====================

  @Test
  void
      givenThreeHundredDeliveriesAcrossStatuses_whenPagingWithCursorLimit20_thenEveryRowReturnedExactlyOnceInCreatedAtIdDescOrder() {
    // Given: 300 deliveries in all six statuses, three per created_at, plus another project's
    // deliveries at the same times
    UUID endpointId = QueueFixture.endpoint(jdbc, project, true, false);
    seedDeliveries(project, endpointId, 300, NEWEST, 3);
    seedDeliveries(
        otherProject, QueueFixture.endpoint(jdbc, otherProject, true, false), 50, NEWEST, 3);
    List<UUID> expected = orderedIds(project, row -> true);

    // When
    List<Page<Delivery>> pages = pageAll(NO_FILTER, 20);

    // Then: 15 full pages, each with a cursor except the last; every row once, in order
    assertThat(pages).hasSize(15);
    assertThat(pages).allSatisfy(page -> assertThat(page.items()).hasSize(20));
    assertThat(pages.subList(0, 14)).allSatisfy(page -> assertThat(page.nextCursor()).isNotNull());
    assertThat(pages.getLast().nextCursor()).isNull();
    List<UUID> paged = ids(pages);
    assertThat(paged).hasSize(300).doesNotHaveDuplicates().containsExactlyElementsOf(expected);
    assertThat(statuses(pages)).containsExactlyInAnyOrder(DeliveryStatus.values());
  }

  @Test
  void givenIdenticalCreatedAtTimestamps_whenPaging_thenIdTieBreakerPreventsSkipsAndDuplicates() {
    // Given: 50 deliveries sharing one created_at
    UUID endpointId = QueueFixture.endpoint(jdbc, project, true, false);
    seedDeliveries(project, endpointId, 50, NEWEST, 50);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(DISTINCT created_at) FROM deliveries WHERE project_id = ?",
                Integer.class,
                project))
        .isOne();
    List<UUID> byIdDescending =
        jdbc.queryForList(
            "SELECT id FROM deliveries WHERE project_id = ? ORDER BY id DESC", UUID.class, project);

    // When: pages of 7 (the last holds 1 row)
    List<Page<Delivery>> pages = pageAll(NO_FILTER, 7);

    // Then
    assertThat(pages).hasSize(8);
    assertThat(pages.getLast().items()).hasSize(1);
    assertThat(ids(pages)).doesNotHaveDuplicates().containsExactlyElementsOf(byIdDescending);
  }

  /** The filters of a delivery list; each case is compared with the same rule applied in Java. */
  enum FilterCase {
    STATUS,
    ENDPOINT,
    EVENT,
    CREATED_AFTER_INCLUSIVE,
    CREATED_BEFORE_EXCLUSIVE,
    CREATED_RANGE,
    STATUS_AND_ENDPOINT
  }

  @ParameterizedTest
  @EnumSource(FilterCase.class)
  void givenStatusEndpointEventAndTimeFilters_whenListing_thenOnlyMatchingRowsReturned(
      FilterCase filterCase) {
    // Given: two endpoints with 36 deliveries each (two per created_at), one event fanned out to
    // both, and another project with deliveries matching every filter value
    UUID first = QueueFixture.endpoint(jdbc, project, true, false);
    UUID second = QueueFixture.endpoint(jdbc, project, true, false);
    seedDeliveries(project, first, 36, NEWEST, 2);
    seedDeliveries(project, second, 36, NEWEST, 2);
    UUID sharedEvent = fanOutToBoth(first, second);
    UUID foreignEndpoint = QueueFixture.endpoint(jdbc, otherProject, true, false);
    seedDeliveries(otherProject, foreignEndpoint, 36, NEWEST, 2);
    // A boundary that some rows sit exactly on
    Instant boundary = NEWEST.minusMillis(5);
    Instant upper = NEWEST.minusMillis(2);
    DeliveryFilter filter =
        switch (filterCase) {
          case STATUS -> new DeliveryFilter(DeliveryStatus.DEAD_LETTERED, null, null, null, null);
          case ENDPOINT -> new DeliveryFilter(null, second, null, null, null);
          case EVENT -> new DeliveryFilter(null, null, sharedEvent, null, null);
          case CREATED_AFTER_INCLUSIVE -> new DeliveryFilter(null, null, null, boundary, null);
          case CREATED_BEFORE_EXCLUSIVE -> new DeliveryFilter(null, null, null, null, boundary);
          case CREATED_RANGE -> new DeliveryFilter(null, null, null, boundary, upper);
          case STATUS_AND_ENDPOINT ->
              new DeliveryFilter(DeliveryStatus.PENDING, first, null, null, null);
        };
    List<UUID> expected = orderedIds(project, matches(filter));
    assertThat(expected).isNotEmpty();
    assertThat(orderedIds(project, row -> true)).hasSizeGreaterThan(expected.size());

    // When: pages of 5
    List<Page<Delivery>> pages = pageAll(filter, 5);

    // Then: exactly the matching rows of this project, in order, each once
    assertThat(ids(pages)).doesNotHaveDuplicates().containsExactlyElementsOf(expected);
    assertThat(pages.stream().flatMap(page -> page.items().stream()))
        .allSatisfy(delivery -> {
          assertThat(delivery.projectId()).isEqualTo(project);
          assertThat(matches(filter).test(delivery)).isTrue();
        });
    if (filterCase == FilterCase.CREATED_AFTER_INCLUSIVE) {
      assertThat(pages.stream().flatMap(page -> page.items().stream()))
          .anySatisfy(delivery -> assertThat(delivery.createdAt()).isEqualTo(boundary));
    }
    if (filterCase == FilterCase.CREATED_BEFORE_EXCLUSIVE
        || filterCase == FilterCase.CREATED_RANGE) {
      assertThat(pages.stream().flatMap(page -> page.items().stream()))
          .noneSatisfy(
              delivery -> assertThat(delivery.createdAt()).isEqualTo(filter.createdBefore()));
    }
  }

  /**
   * CodeRabbit PR #35 M1: {@code created_at} has microsecond precision but a filter instant may
   * carry nanoseconds. pgJDBC rounds a bound {@code OffsetDateTime} to the nearest microsecond, so
   * {@code createdAfter = B + 400 ns} once bound as {@code B} and admitted the row at {@code B}
   * (created before the instant), and {@code createdBefore = B + 400 ns} excluded it. Each bound is
   * now raised to the next whole microsecond, which selects exactly the rows the instant does.
   */
  @ParameterizedTest(name = "{0} B{1}ns")
  @CsvSource({
    "AFTER, -999",
    "AFTER, -501",
    "AFTER, -500",
    "AFTER, -499",
    "AFTER, -1",
    "AFTER, 0",
    "AFTER, 1",
    "AFTER, 400",
    "AFTER, 499",
    "AFTER, 500",
    "AFTER, 999",
    "BEFORE, -999",
    "BEFORE, -500",
    "BEFORE, -1",
    "BEFORE, 0",
    "BEFORE, 1",
    "BEFORE, 400",
    "BEFORE, 499",
    "BEFORE, 500",
    "BEFORE, 999"
  })
  void givenSubMicrosecondTimeFilter_whenListing_thenExactlyTheRowsTheInstantAdmits(
      String bound, long offsetNanos) {
    // Given: rows one microsecond before, at and one microsecond after the boundary B
    UUID endpointId = QueueFixture.endpoint(jdbc, project, true, false);
    Instant boundary = NEWEST.minusMillis(3);
    for (long micros = -1; micros <= 1; micros++) {
      seedDeliveries(project, endpointId, 1, boundary.plusNanos(micros * 1_000), 1);
    }
    Instant instant = boundary.plusNanos(offsetNanos);
    DeliveryFilter filter =
        "AFTER".equals(bound)
            ? new DeliveryFilter(null, null, null, instant, null)
            : new DeliveryFilter(null, null, null, null, instant);
    List<UUID> expected = orderedIds(project, matches(filter));

    // When
    List<Page<Delivery>> pages = pageAll(filter, 5);

    // Then: the rows the instant admits, compared exactly in Java
    assertThat(orderedIds(project, row -> true)).hasSize(3);
    assertThat(ids(pages)).as("%s %s", bound, instant).containsExactlyElementsOf(expected);
  }

  @Test
  void givenCursorFromAnotherProject_whenListing_thenOnlyAuthenticatedProjectRowsReturned() {
    // Given: two projects with deliveries at the same times, and a position taken from the middle
    // of the other project's history
    seedDeliveries(project, QueueFixture.endpoint(jdbc, project, true, false), 40, NEWEST, 2);
    seedDeliveries(
        otherProject, QueueFixture.endpoint(jdbc, otherProject, true, false), 40, NEWEST, 2);
    Delivery foreign = repository.page(otherProject, NO_FILTER, null, 21).get(19);
    DeliveryPosition foreignPosition = new DeliveryPosition(foreign.createdAt(), foreign.id());

    // When: the position is applied to the authenticated project's list
    List<Delivery> page = repository.page(project, NO_FILTER, foreignPosition, 101);

    // Then: only this project's rows, exactly those after the position
    List<UUID> expected =
        orderedIds(
            project,
            row ->
                row.createdAt().isBefore(foreign.createdAt())
                    || (row.createdAt().equals(foreign.createdAt())
                        && pgCompare(row.id(), foreign.id()) < 0));
    assertThat(page).allSatisfy(delivery -> assertThat(delivery.projectId()).isEqualTo(project));
    assertThat(page.stream().map(Delivery::id).toList()).containsExactlyElementsOf(expected);
    // Then: a cursor issued to the other project is refused outright by the service
    String foreignCursor = service.deliveries(otherProject, NO_FILTER, 5, null).nextCursor();
    assertThat(foreignCursor).isNotNull();
    assertThatThrownBy(() -> service.deliveries(project, NO_FILTER, 5, foreignCursor))
        .isInstanceOf(InvalidCursorException.class)
        .hasMessage("Invalid cursor");
  }

  static Stream<Arguments> malformedCursors() {
    String scope = KeysetCursor.scope("deliveries", UUID.randomUUID());
    String valid = KeysetCursor.encode(new DeliveryPosition(NEWEST, UUID.randomUUID()), scope);
    String binding = text(valid).substring(text(valid).lastIndexOf('|') + 1);
    String uuid = "0f8fad5b-d9cb-469f-a165-70867728950e";
    return Stream.of(
        Arguments.of("not base64url", "%%%", scope),
        Arguments.of("padded base64", valid + "=", scope),
        Arguments.of("missing separator", base64("1764590400.000000000" + uuid + binding), scope),
        Arguments.of("8-digit nanos", base64("1764590400.00000000|" + uuid + "|" + binding), scope),
        Arguments.of("non-UUID", base64("1764590400.000000000|not-a-uuid|" + binding), scope),
        Arguments.of(
            "upper-case UUID",
            base64("1764590400.000000000|" + uuid.toUpperCase() + "|" + binding),
            scope),
        Arguments.of(
            "negative number", base64("-1764590400.000000000|" + uuid + "|" + binding), scope),
        Arguments.of(
            "leading zero", base64("01764590400.000000000|" + uuid + "|" + binding), scope),
        Arguments.of(
            "beyond year 9999", base64("253402300800.000000000|" + uuid + "|" + binding), scope),
        Arguments.of("empty string", "", scope),
        Arguments.of("other scope", valid, KeysetCursor.scope("deliveries", UUID.randomUUID())),
        Arguments.of("sequence cursor", KeysetCursor.encode(new SequencePosition(3), scope), scope),
        Arguments.of("over 128 characters", "A".repeat(129), scope));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("malformedCursors")
  void givenMalformedOrTamperedCursor_whenDecoding_thenInvalidCursorException(
      String description, String cursor, String scope) {
    // Given: a cursor that is not exactly what the codec writes for this scope

    // When / Then
    assertThatThrownBy(() -> KeysetCursor.decodeDelivery(cursor, scope))
        .as(description)
        .isInstanceOf(InvalidCursorException.class)
        .hasMessage("Invalid cursor");
  }

  // ==================== INDEX PLAN TESTS ====================

  @UsesSeededFixture
  @ParameterizedTest(name = "plan_cache_mode={0}, cursor={1}")
  @CsvSource({
    "force_custom_plan, false",
    "force_custom_plan, true",
    "force_generic_plan, false",
    "force_generic_plan, true"
  })
  void
      givenFiveThousandDeliveriesOnOneEndpoint_whenExplainListByEndpointWithSeqScanDisabled_thenPlanUsesEndpointHistoryIndexAndHasNoSortNode(
          String planCacheMode, boolean withCursor) throws SQLException, IOException {
    // Given: 5,000 deliveries on one endpoint among 10,000 more of the project and another project
    UUID endpointId = useHistory();
    DeliveryFilter filter = new DeliveryFilter(null, endpointId, null, null, null);
    Delivery middle = repository.page(project, filter, null, 101).get(99);

    // When
    JsonNode explain =
        explainPage(
            planCacheMode,
            filter,
            withCursor ? new DeliveryPosition(middle.createdAt(), middle.id()) : null,
            "uuid, uuid",
            "'" + project + "', '" + endpointId + "'",
            "endpoint-" + planCacheMode + "-" + withCursor);

    // Then
    assertIndexServesPage(explain, "idx_deliveries_endpoint_history", withCursor);
  }

  @UsesSeededFixture
  @ParameterizedTest(name = "plan_cache_mode={0}, cursor={1}")
  @CsvSource({
    "force_custom_plan, false",
    "force_custom_plan, true",
    "force_generic_plan, false",
    "force_generic_plan, true"
  })
  void
      givenUnfilteredFirstPage_whenExplainWithSeqScanDisabled_thenPlanUsesProjectCreatedIndexAndHasNoSortNode(
          String planCacheMode, boolean withCursor) throws SQLException, IOException {
    // Given
    useHistory();
    Delivery middle = repository.page(project, NO_FILTER, null, 101).get(99);

    // When
    JsonNode explain =
        explainPage(
            planCacheMode,
            NO_FILTER,
            withCursor ? new DeliveryPosition(middle.createdAt(), middle.id()) : null,
            "uuid",
            "'" + project + "'",
            "unfiltered-" + planCacheMode + "-" + withCursor);

    // Then
    assertIndexServesPage(explain, "idx_deliveries_project_created", withCursor);
  }

  @UsesSeededFixture
  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void
      givenDeadLetterHistory_whenExplainStatusFilteredPage_thenPlanUsesHistoryIndexAndHasNoSortNode(
          String planCacheMode) throws SQLException, IOException {
    // Given: the dead-letter view (status=DEAD_LETTERED) over the same history
    useHistory();
    DeliveryFilter filter =
        new DeliveryFilter(DeliveryStatus.DEAD_LETTERED, null, null, null, null);

    // When
    JsonNode explain =
        explainPage(
            planCacheMode,
            filter,
            null,
            "uuid, varchar",
            "'" + project + "', 'DEAD_LETTERED'",
            "status-" + planCacheMode);

    // Then: V11's status index already serves this order
    assertIndexServesPage(explain, "idx_deliveries_history", false);
  }

  /**
   * The event page of an event in the middle of the project's history, its 300 deliveries sharing
   * one {@code created_at} as one fan-out writes them. With V25's first proposal, {@code
   * idx_deliveries_event (project_id, event_id)}, PostgreSQL 18.7 planned an event page as a walk
   * of {@code idx_deliveries_project_created} that read and discarded every newer delivery of the
   * project (7,500 here; all 10,000 for an event older than all of them), and the generic plan
   * sorted the event's rows.
   */
  @UsesSeededFixture
  @ParameterizedTest(name = "plan_cache_mode={0}, cursor={1}")
  @CsvSource({
    "force_custom_plan, false",
    "force_custom_plan, true",
    "force_generic_plan, false",
    "force_generic_plan, true"
  })
  void
      givenEventFannedOutToThreeHundredEndpoints_whenExplainEventPage_thenPlanUsesEventIndexAndHasNoSortNode(
          String planCacheMode, boolean withCursor) throws SQLException, IOException {
    // Given: one event with 300 deliveries (the fan-out cap is 1,000) fanned out 2.5 s before
    // the newest of the project's 10,000 other deliveries, so about 7,500 of them are newer and a
    // scan in created_at order would pass them first
    useHistory();
    UUID eventId = UUID.randomUUID();
    seedEvent(eventId, project);
    OffsetDateTime fannedOutAt = NEWEST.minusMillis(2_500).atOffset(ZoneOffset.UTC);
    jdbc.update(
        INSERT_FAN_OUT,
        project,
        300,
        eventId,
        fannedOutAt,
        fannedOutAt,
        fannedOutAt,
        fannedOutAt,
        fannedOutAt);
    jdbc.execute("ANALYZE deliveries");
    DeliveryFilter filter = new DeliveryFilter(null, null, eventId, null, null);
    Delivery middle = repository.page(project, filter, null, 101).get(99);

    // When
    JsonNode explain =
        explainPage(
            planCacheMode,
            filter,
            withCursor ? new DeliveryPosition(middle.createdAt(), middle.id()) : null,
            "uuid, uuid",
            "'" + project + "', '" + eventId + "'",
            "event-" + planCacheMode + "-" + withCursor);

    // Then: whatever the plan, only the event's own deliveries are read, through an index on the
    // event, and a sort takes in at most those 300 rows
    List<JsonNode> nodes = nodes(explain);
    assertThat(explain.path("Plan").path("Actual Rows").asDouble()).isEqualTo(21.0);
    List<JsonNode> scans = nodes.stream().filter(node -> node.has("Relation Name")).toList();
    assertThat(scans)
        .isNotEmpty()
        .allSatisfy(scan -> {
          assertThat(EVENT_INDEXES).contains(scan.path("Index Name").asString());
          assertThat(rowsRead(scan)).isLessThanOrEqualTo(300.0);
        });
    assertThat(nodes)
        .filteredOn(node -> node.path("Node Type").asString().contains("Sort"))
        .allSatisfy(
            sort -> assertThat(rowsRead(sort.path("Plans").get(0))).isLessThanOrEqualTo(300.0));
    // Then: a custom plan, which sees the event's real row count, reads the page in index order
    if (planCacheMode.equals("force_custom_plan")) {
      assertIndexServesPage(explain, "idx_deliveries_event", withCursor);
    }
  }

  @UsesSeededFixture
  @ParameterizedTest(name = "plan_cache_mode={0}, cursor={1}")
  @CsvSource({
    "force_custom_plan, false",
    "force_custom_plan, true",
    "force_generic_plan, false",
    "force_generic_plan, true"
  })
  void
      givenDeliveryWithManyAttemptsAmongHistory_whenExplainAttemptPage_thenPlanUsesAttemptIndexAndHasNoSortNode(
          String planCacheMode, boolean withCursor) throws SQLException, IOException {
    // Given: one delivery with 120 attempts in 40 cycles among 45,000 attempts of 15,000 others
    UUID delivery = useAttemptHistory();

    // When: a default-size page (50 attempts and the look-ahead row), after attempt 50 or not
    JsonNode explain =
        explain(
            planCacheMode,
            true,
            DeliveryQueryRepository.attemptsSql(withCursor),
            "uuid, uuid" + (withCursor ? ", integer" : "") + ", integer",
            "'" + project + "', '" + delivery + "'" + (withCursor ? ", 50" : "") + ", 51",
            "attempts-" + planCacheMode + "-" + withCursor);

    // Then: an attempt-number index read in order, the position in its index condition
    assertOrderedIndexRead(
        explain,
        ATTEMPT_INDEXES,
        "delivery_attempts",
        51,
        withCursor ? "attempt_number > " : null,
        true);
  }

  @UsesSeededFixture
  @ParameterizedTest(name = "plan_cache_mode={0}, cursor={1}")
  @CsvSource({
    "force_custom_plan, false",
    "force_custom_plan, true",
    "force_generic_plan, false",
    "force_generic_plan, true"
  })
  void
      givenDeliveryWithManyCyclesAmongHistory_whenExplainCyclePage_thenPlanUsesCyclePrimaryKeyAndHasNoSortNode(
          String planCacheMode, boolean withCursor) throws SQLException, IOException {
    // Given: one delivery with 40 cycles among 15,000 deliveries with one cycle each
    UUID delivery = useAttemptHistory();

    // When: a page of 20 cycles and the look-ahead row, after cycle 10 or not
    JsonNode explain =
        explain(
            planCacheMode,
            true,
            DeliveryQueryRepository.cyclesSql(withCursor),
            "uuid, uuid" + (withCursor ? ", integer" : "") + ", integer",
            "'" + project + "', '" + delivery + "'" + (withCursor ? ", 10" : "") + ", 21",
            "cycles-" + planCacheMode + "-" + withCursor);

    // Then: the (project_id, delivery_id, cycle_number) primary key read in order
    assertOrderedIndexRead(
        explain,
        Set.of("delivery_cycles_pkey"),
        "delivery_cycles",
        21,
        withCursor ? "cycle_number > " : null,
        false);
  }

  @UsesSeededFixture
  @ParameterizedTest(name = "plan_cache_mode={0}")
  @ValueSource(strings = {"force_custom_plan", "force_generic_plan"})
  void givenHistory_whenExplainLookupsByProjectAndId_thenEachIsOneUniqueIndexProbe(
      String planCacheMode) throws SQLException, IOException {
    // Given: 15,000 deliveries, each with its own event; sequential scans stay enabled
    useHistory();
    Delivery delivery = repository.page(project, NO_FILTER, null, 101).get(50);
    String arguments = "'" + project + "', '" + delivery.id() + "'";
    String eventArguments = "'" + project + "', '" + delivery.eventId() + "'";

    // When: GET /v1/deliveries/{id}, the 404 check of attempts and cycles, and the event check
    List<JsonNode> plans =
        List.of(
            explain(
                planCacheMode,
                false,
                DeliveryQueryRepository.FIND,
                "uuid, uuid",
                arguments,
                "find-" + planCacheMode),
            explain(
                planCacheMode,
                false,
                DeliveryQueryRepository.EXISTS,
                "uuid, uuid",
                arguments,
                "exists-" + planCacheMode),
            explain(
                planCacheMode,
                false,
                DeliveryQueryRepository.EVENT_EXISTS,
                "uuid, uuid",
                eventArguments,
                "event-exists-" + planCacheMode));

    // Then: each reads its table through one unique-index probe that finds the one row
    for (JsonNode explain : plans) {
      List<JsonNode> scans =
          nodes(explain).stream().filter(node -> node.has("Relation Name")).toList();
      assertThat(scans)
          .hasSize(1)
          .allSatisfy(scan -> {
            assertThat(isIndexScan(scan)).as(scan.path("Node Type").asString()).isTrue();
            assertThat(PROJECT_ID_INDEXES).contains(scan.path("Index Name").asString());
            assertThat(scan.path("Actual Rows").asDouble()).isEqualTo(1.0);
            assertThat(scan.path("Rows Removed by Filter").asDouble()).isZero();
          });
    }
  }

  // ==================== ATTEMPT AND CYCLE TESTS ====================

  @Test
  void
      givenDeliveryWithAttemptsInTwoCycles_whenPagingAttemptsLimitTwo_thenAttemptNumbersAscendAcrossCyclesWithoutGaps() {
    // Given: three attempts in cycle 0 (dead-lettered) and two in replayed cycle 1 (delivered)
    UUID delivery = seedReplayedDelivery(project);

    // When: exactly three pages of 2 attempts and two pages of 1 cycle, each continued with the
    // previous page's cursor (a fixed count, so a repeated cursor cannot keep the loop going)
    List<Page<DeliveryAttempt>> attemptPages = new ArrayList<>();
    String cursor = null;
    for (int index = 0; index < 3; index++) {
      Page<DeliveryAttempt> page = service.attempts(project, delivery, 2, cursor);
      attemptPages.add(page);
      cursor = page.nextCursor();
    }
    List<Page<DeliveryCycle>> cyclePages = new ArrayList<>();
    cursor = null;
    for (int index = 0; index < 2; index++) {
      Page<DeliveryCycle> page = service.cycles(project, delivery, 1, cursor);
      cyclePages.add(page);
      cursor = page.nextCursor();
    }
    List<DeliveryAttempt> attempts =
        attemptPages.stream().flatMap(page -> page.items().stream()).toList();
    List<DeliveryCycle> cycles =
        cyclePages.stream().flatMap(page -> page.items().stream()).toList();

    // Then: attempt pages of 2, 2 and 1 and cycle pages of 1 and 1, with a new cursor between
    // pages and none after the last
    assertThat(attemptPages.stream().map(page -> page.items().size()).toList())
        .containsExactly(2, 2, 1);
    assertThat(attemptPages.get(0).nextCursor()).isNotNull();
    assertThat(attemptPages.get(1).nextCursor())
        .isNotNull()
        .isNotEqualTo(attemptPages.get(0).nextCursor());
    assertThat(attemptPages.get(2).nextCursor()).isNull();
    assertThat(cyclePages.stream().map(page -> page.items().size()).toList()).containsExactly(1, 1);
    assertThat(cyclePages.get(0).nextCursor()).isNotNull();
    assertThat(cyclePages.get(1).nextCursor()).isNull();
    // Then: 1..5 in order with their cycles; cycles 0 and 1
    assertThat(attempts.stream().map(DeliveryAttempt::attemptNumber).toList())
        .containsExactly(1, 2, 3, 4, 5);
    assertThat(attempts.stream().map(DeliveryAttempt::cycleNumber).toList())
        .containsExactly(0, 0, 0, 1, 1);
    assertThat(cycles.stream().map(DeliveryCycle::number).toList()).containsExactly(0, 1);
    assertThat(cycles.getFirst().terminalStatus()).isEqualTo(DeliveryStatus.DEAD_LETTERED);
    assertThat(cycles.getLast().terminalStatus()).isEqualTo(DeliveryStatus.DELIVERED);
    assertThat(cycles).allSatisfy(cycle -> assertThat(cycle.deliveryId()).isEqualTo(delivery));
  }

  @Test
  void givenDeliveryOwnedByAnotherProject_whenFindAttemptsOrCycles_thenNotFoundNotEmptyList() {
    // Given: the other project's delivery with attempts and cycles
    UUID foreign = seedReplayedDelivery(otherProject);

    // When / Then: the repository finds nothing under the authenticated project
    assertThat(repository.find(project, foreign)).isEmpty();
    assertThat(repository.exists(project, foreign)).isFalse();
    assertThat(repository.attemptsAfter(project, foreign, null, 101)).isEmpty();
    assertThat(repository.cyclesAfter(project, foreign, null, 101)).isEmpty();
    // Then: the service answers not found, never an empty list
    assertThatThrownBy(() -> service.delivery(project, foreign))
        .isInstanceOf(DeliveryNotFoundException.class);
    assertThatThrownBy(() -> service.attempts(project, foreign, null, null))
        .isInstanceOf(DeliveryNotFoundException.class);
    assertThatThrownBy(() -> service.cycles(project, foreign, null, null))
        .isInstanceOf(DeliveryNotFoundException.class);
    // Then: the owner reads all of it
    assertThat(service.attempts(otherProject, foreign, null, null).items()).hasSize(5);
    assertThat(service.cycles(otherProject, foreign, null, null).items()).hasSize(2);
  }

  // ==================== HELPERS ====================

  private void bindQueries() {
    repository = new DeliveryQueryRepository(jdbc);
    service = new DeliveryQueryService(repository);
  }

  /**
   * Runs the test on its copy of the history fixture ({@link #seedHistory} on a new endpoint of the
   * project, seeded once per class) and returns that endpoint.
   */
  private UUID useHistory() {
    History history =
        useFixture(
            "readhistory",
            History.class,
            () -> {
              seedOtherProject();
              UUID endpointId = QueueFixture.endpoint(jdbc, project, true, false);
              seedHistory(endpointId);
              return new History(otherProject, endpointId);
            });
    bindQueries();
    otherProject = history.otherProject();
    return history.endpoint();
  }

  /**
   * Runs the test on its copy of the attempt-history fixture ({@link #seedAttemptHistory}, seeded
   * once per class) and returns the delivery with 120 attempts.
   */
  private UUID useAttemptHistory() {
    AttemptHistory history =
        useFixture(
            "readattempts",
            AttemptHistory.class,
            () -> {
              seedOtherProject();
              UUID delivery = seedAttemptHistory();
              return new AttemptHistory(otherProject, delivery);
            });
    bindQueries();
    otherProject = history.otherProject();
    return history.delivery();
  }

  /** What {@link #setUp()} does for a test without a seeded fixture, in a fixture's seeder. */
  private void seedOtherProject() {
    bindQueries();
    otherProject = UUID.randomUUID();
    seedProject(otherProject, organizationId, otherProject.toString());
  }

  /** The history fixture: the other project and the endpoint with 5,000 deliveries. */
  private record History(UUID otherProject, UUID endpoint) {}

  /** The attempt-history fixture: the other project and the delivery with 120 attempts. */
  private record AttemptHistory(UUID otherProject, UUID delivery) {}

  private void seedDeliveries(
      UUID projectId, UUID endpointId, int count, Instant newest, int rowsPerInstant) {
    jdbc.update(
        INSERT_DELIVERIES,
        newest.atOffset(ZoneOffset.UTC),
        rowsPerInstant,
        count,
        projectId,
        projectId,
        endpointId);
  }

  /**
   * 5,000 deliveries on {@code endpointId}, 5,000 on 50 other endpoints of the project and 5,000 of
   * another project, then {@code ANALYZE}.
   */
  private void seedHistory(UUID endpointId) {
    seedDeliveries(project, endpointId, 5_000, NEWEST, 1);
    for (int index = 0; index < 50; index++) {
      seedDeliveries(project, QueueFixture.endpoint(jdbc, project, true, false), 100, NEWEST, 1);
    }
    seedDeliveries(
        otherProject, QueueFixture.endpoint(jdbc, otherProject, true, false), 5_000, NEWEST, 1);
    jdbc.execute("ANALYZE deliveries, delivery_cycles, events, endpoints");
    assertThat(jdbc.queryForObject("SELECT count(*) FROM deliveries", Integer.class))
        .isEqualTo(15_000);
  }

  /**
   * {@link #seedHistory} with three attempts per delivery in cycle 0, except one delivery of the
   * project that also has cycles 1 to 39 (replays) with three attempts each, numbered 1 to 120
   * across its cycles; then {@code ANALYZE}. Returns that delivery.
   */
  private UUID seedAttemptHistory() {
    seedHistory(QueueFixture.endpoint(jdbc, project, true, false));
    UUID target = repository.page(project, NO_FILTER, null, 2).getFirst().id();
    UUID apiKey = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'plan',?,?)",
        apiKey,
        project,
        apiKey.toString().substring(0, 12),
        "b".repeat(64));
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,terminal_status,terminal_at,replay_key,replay_fingerprint,
            actor_api_key_id,reason)
          SELECT d.project_id, d.id, c, d.cycle_started_at + c * interval '1 minute',
            d.cycle_started_at + c * interval '1 minute' + interval '1 day', 'v2', 8,
            'DEAD_LETTERED', d.cycle_started_at + c * interval '1 minute' + interval '30 seconds',
            'plan-replay-' || c, repeat('c', 64), ?, 'manual-replay'
          FROM deliveries d CROSS JOIN generate_series(1, 39) c
          WHERE d.project_id = ? AND d.id = ?
          """,
          apiKey,
          project,
          target);
      jdbc.update(
          """
          INSERT INTO delivery_attempts(id,project_id,delivery_id,attempt_number,cycle_number,
            lease_token,started_at,completed_at,outcome,http_status,duration_ms,error_code)
          SELECT gen_random_uuid(), c.project_id, c.delivery_id, c.cycle_number * 3 + a,
            c.cycle_number, gen_random_uuid(), c.started_at + a * interval '1 second',
            c.started_at + a * interval '1 second' + interval '25 milliseconds',
            'RETRYABLE_FAILURE', 503, 25, 'HTTP_5XX'
          FROM delivery_cycles c CROSS JOIN generate_series(1, 3) a
          """);
    });
    jdbc.execute("ANALYZE delivery_attempts, delivery_cycles");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM delivery_attempts WHERE project_id = ? AND delivery_id = ?",
                Integer.class,
                project,
                target))
        .isEqualTo(120);
    return target;
  }

  /** One event of the project fanned out to both endpoints, newer than every seeded row. */
  private UUID fanOutToBoth(UUID first, UUID second) {
    UUID eventId = UUID.randomUUID();
    seedEvent(eventId, project);
    tx.executeWithoutResult(status -> {
      for (UUID endpointId : List.of(first, second)) {
        UUID id = UUID.randomUUID();
        jdbc.update(
            """
            INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
              attempt_count,next_attempt_at,cycle_number,cycle_attempt_count,cycle_started_at,
              cycle_deadline,policy_version,max_attempts,created_at,updated_at)
            VALUES (?,?,?,?,'https://8.8.8.8/read-api','PENDING',0,?,0,0,?,?,'v2',8,?,?)
            """,
            id,
            project,
            eventId,
            endpointId,
            NEWEST.atOffset(ZoneOffset.UTC),
            NEWEST.atOffset(ZoneOffset.UTC),
            NEWEST.plusSeconds(86_400).atOffset(ZoneOffset.UTC),
            NEWEST.plusMillis(1).atOffset(ZoneOffset.UTC),
            NEWEST.plusMillis(1).atOffset(ZoneOffset.UTC));
        jdbc.update(
            """
            INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
              policy_version,max_attempts)
            VALUES (?,?,0,?,?,'v2',8)
            """,
            project,
            id,
            NEWEST.atOffset(ZoneOffset.UTC),
            NEWEST.plusSeconds(86_400).atOffset(ZoneOffset.UTC));
      }
    });
    return eventId;
  }

  /**
   * A delivered delivery of {@code projectId}: cycle 0 dead-lettered after attempts 1 to 3, cycle 1
   * (a replay by an API key of the project) delivered by attempt 5 after attempt 4 failed.
   */
  private UUID seedReplayedDelivery(UUID projectId) {
    UUID endpointId = QueueFixture.endpoint(jdbc, projectId, true, false);
    UUID eventId = UUID.randomUUID();
    seedEvent(eventId, projectId);
    UUID apiKey = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO api_keys(id,project_id,name,key_prefix,key_hash) VALUES (?,?,'read',?,?)",
        apiKey,
        projectId,
        apiKey.toString().substring(0, 12),
        "b".repeat(64));
    UUID id = UUID.randomUUID();
    Instant start = NEWEST.minusSeconds(3_600);
    tx.executeWithoutResult(status -> {
      jdbc.update(
          """
          INSERT INTO deliveries(id,project_id,event_id,endpoint_id,destination_url,status,
            attempt_count,cycle_number,cycle_attempt_count,cycle_started_at,cycle_deadline,
            policy_version,max_attempts,terminal_at,created_at,updated_at)
          VALUES (?,?,?,?,'https://8.8.8.8/read-api','DELIVERED',5,1,2,?,?,'v2',8,?,?,?)
          """,
          id,
          projectId,
          eventId,
          endpointId,
          start.plusSeconds(600).atOffset(ZoneOffset.UTC),
          start.plusSeconds(87_000).atOffset(ZoneOffset.UTC),
          start.plusSeconds(700).atOffset(ZoneOffset.UTC),
          start.atOffset(ZoneOffset.UTC),
          start.plusSeconds(700).atOffset(ZoneOffset.UTC));
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,terminal_status,terminal_at)
          VALUES (?,?,0,?,?,'v2',8,'DEAD_LETTERED',?)
          """,
          projectId,
          id,
          start.atOffset(ZoneOffset.UTC),
          start.plusSeconds(86_400).atOffset(ZoneOffset.UTC),
          start.plusSeconds(300).atOffset(ZoneOffset.UTC));
      jdbc.update(
          """
          INSERT INTO delivery_cycles(project_id,delivery_id,cycle_number,started_at,deadline,
            policy_version,max_attempts,terminal_status,terminal_at,replay_key,replay_fingerprint,
            actor_api_key_id,reason)
          VALUES (?,?,1,?,?,'v2',8,'DELIVERED',?,'read-replay-1',?,?,'manual-replay')
          """,
          projectId,
          id,
          start.plusSeconds(600).atOffset(ZoneOffset.UTC),
          start.plusSeconds(87_000).atOffset(ZoneOffset.UTC),
          start.plusSeconds(700).atOffset(ZoneOffset.UTC),
          "c".repeat(64),
          apiKey);
      for (int number = 1; number <= 5; number++) {
        boolean last = number == 5;
        jdbc.update(
            """
            INSERT INTO delivery_attempts(id,project_id,delivery_id,attempt_number,cycle_number,
              lease_token,started_at,completed_at,outcome,http_status,duration_ms,error_code)
            VALUES (?,?,?,?,?,?,?,?,?,?,25,?)
            """,
            UUID.randomUUID(),
            projectId,
            id,
            number,
            number <= 3 ? 0 : 1,
            UUID.randomUUID(),
            start.plusSeconds(number * 60L).atOffset(ZoneOffset.UTC),
            start.plusSeconds(number * 60L + 1).atOffset(ZoneOffset.UTC),
            last ? "SUCCEEDED" : "RETRYABLE_FAILURE",
            last ? 200 : 503,
            last ? null : "HTTP_5XX");
      }
    });
    return id;
  }

  /** Every page of {@code filter} through the service, following each next cursor. */
  private List<Page<Delivery>> pageAll(DeliveryFilter filter, int limit) {
    List<Page<Delivery>> pages = new ArrayList<>();
    String cursor = null;
    do {
      Page<Delivery> page = service.deliveries(project, filter, limit, cursor);
      assertThat(page.items()).hasSizeLessThanOrEqualTo(limit);
      assertThat(page.limit()).isEqualTo(limit);
      pages.add(page);
      cursor = page.nextCursor();
      assertThat(pages).as("paging terminates").hasSizeLessThan(1_000);
    } while (cursor != null);
    return pages;
  }

  /**
   * The ids of the project's deliveries that {@code filter} admits, by {@code created_at DESC, id
   * DESC} as PostgreSQL orders them (UUIDs compare as unsigned bytes there, unlike {@link
   * UUID#compareTo}, so the order is read from the database).
   */
  private List<UUID> orderedIds(UUID projectId, Predicate<Delivery> filter) {
    List<Delivery> all =
        jdbc.query(
            "SELECT * FROM deliveries WHERE project_id = ? ORDER BY created_at DESC, id DESC",
            (rs, row) -> DeliveryRowMappers.delivery(rs),
            projectId);
    return all.stream().filter(filter).map(Delivery::id).toList();
  }

  private static Predicate<Delivery> matches(DeliveryFilter filter) {
    return delivery ->
        (filter.status() == null || delivery.status() == filter.status())
            && (filter.endpointId() == null || delivery.endpointId().equals(filter.endpointId()))
            && (filter.eventId() == null || delivery.eventId().equals(filter.eventId()))
            && (filter.createdAfter() == null
                || !delivery.createdAt().isBefore(filter.createdAfter()))
            && (filter.createdBefore() == null
                || delivery.createdAt().isBefore(filter.createdBefore()));
  }

  private static List<UUID> ids(List<Page<Delivery>> pages) {
    return pages.stream().flatMap(page -> page.items().stream()).map(Delivery::id).toList();
  }

  private static Set<DeliveryStatus> statuses(List<Page<Delivery>> pages) {
    Set<DeliveryStatus> statuses = new HashSet<>();
    pages.forEach(page -> page.items().forEach(delivery -> statuses.add(delivery.status())));
    return statuses;
  }

  /**
   * Prepares the repository's page statement for {@code filter} (its JDBC placeholders become
   * {@code $1} to {@code $n}) and explains one execution with sequential scans disabled. {@code
   * filterTypes} and {@code filterValues} are the leading parameters (project and filters); the
   * position, if any, and the fetch size follow.
   */
  private JsonNode explainPage(
      String planCacheMode,
      DeliveryFilter filter,
      DeliveryPosition after,
      String filterTypes,
      String filterValues,
      String evidenceName)
      throws SQLException, IOException {
    String types = filterTypes + (after == null ? "" : ", timestamptz, uuid") + ", integer";
    String values =
        filterValues
            + (after == null ? "" : ", '" + after.createdAt() + "', '" + after.id() + "'")
            + ", 21";
    return explain(
        planCacheMode,
        true,
        DeliveryQueryRepository.pageSql(filter, after != null),
        types,
        values,
        evidenceName);
  }

  /**
   * Prepares {@code sql} (its JDBC placeholders become {@code $1} to {@code $n}, of {@code types})
   * and explains one execution with {@code values} under {@code planCacheMode}, with sequential
   * scans disabled when {@code seqScanOff}; the plan JSON is written as evidence.
   */
  private JsonNode explain(
      String planCacheMode,
      boolean seqScanOff,
      String sql,
      String types,
      String values,
      String evidenceName)
      throws SQLException, IOException {
    String prepared = sql;
    int parameters = (int) prepared.chars().filter(character -> character == '?').count();
    for (int parameter = 1; parameter <= parameters; parameter++) {
      prepared = prepared.replaceFirst("\\?", "\\$" + parameter);
    }
    String planJson;
    try (Connection connection = source.getConnection();
        Statement statement = connection.createStatement()) {
      statement.execute("PREPARE read_page(" + types + ") AS " + prepared);
      statement.execute("SET plan_cache_mode = " + planCacheMode);
      if (seqScanOff) {
        statement.execute("SET enable_seqscan = off");
      }
      try (ResultSet plan =
          statement.executeQuery(
              "EXPLAIN (ANALYZE, BUFFERS, FORMAT JSON) EXECUTE read_page(" + values + ")")) {
        assertThat(plan.next()).isTrue();
        planJson = plan.getString(1);
      }
    }
    Files.createDirectories(PLAN_DIRECTORY);
    Files.writeString(PLAN_DIRECTORY.resolve(evidenceName + ".json"), planJson);
    JsonNode explain = JsonMapper.builder().build().readTree(planJson).get(0);
    log.info(
        "read page plan {}: execution {} ms, nodes {}",
        evidenceName,
        explain.path("Execution Time").asDouble(),
        nodes(explain).stream()
            .map(node ->
                node.path("Node Type").asString() + "/" + node.path("Index Name").asString())
            .toList());
    return explain;
  }

  /**
   * The page is read in index order from {@code index}: the named index is scanned, nothing is
   * sorted, deliveries are never scanned sequentially, the limit row count comes back, and a cursor
   * position is an index condition, not a filter applied after the scan.
   */
  private static void assertIndexServesPage(JsonNode explain, String index, boolean withCursor) {
    assertOrderedIndexRead(
        explain,
        Set.of(index),
        "deliveries",
        21,
        withCursor ? "ROW(created_at, id) <" : null,
        false);
  }

  /**
   * A page of {@code table} read in index order from one of {@code indexes}: such an index is
   * scanned, nothing is sorted, {@code table} is never scanned sequentially, no row is read and
   * discarded, the {@code rows} the limit asks for come back, and a cursor position ({@code
   * cursorCondition}, or {@code null} for a first page) is an index condition of that scan. The
   * scan has no filter, or only the tenant predicate when {@code tenantFilterAllowed}.
   */
  private static void assertOrderedIndexRead(
      JsonNode explain,
      Set<String> indexes,
      String table,
      double rows,
      String cursorCondition,
      boolean tenantFilterAllowed) {
    List<JsonNode> nodes = nodes(explain);
    assertThat(explain.path("Plan").path("Node Type").asString()).isEqualTo("Limit");
    assertThat(explain.path("Plan").path("Actual Rows").asDouble()).isEqualTo(rows);
    List<JsonNode> scans =
        nodes.stream()
            .filter(
                node -> isIndexScan(node) && indexes.contains(node.path("Index Name").asString()))
            .toList();
    assertThat(scans).as("an index scan of one of %s", indexes).hasSize(1);
    assertThat(nodes)
        .as("no sort node")
        .noneMatch(node -> node.path("Node Type").asString().contains("Sort"));
    assertThat(nodes)
        .as("no row read and discarded by a filter")
        .allSatisfy(node -> assertThat(node.path("Rows Removed by Filter").asDouble()).isZero());
    assertThat(nodes)
        .as("no sequential scan of %s", table)
        .noneMatch(node ->
            node.path("Node Type").asString().equals("Seq Scan")
                && node.path("Relation Name").asString().equals(table));
    JsonNode scan = scans.getFirst();
    if (cursorCondition != null) {
      assertThat(scan.path("Index Cond").asString()).contains(cursorCondition);
    }
    if (tenantFilterAllowed && !scan.path("Filter").isMissingNode()) {
      assertThat(scan.path("Filter").asString()).matches(TENANT_FILTER);
    } else {
      assertThat(scan.path("Filter").isMissingNode()).as("scan filter").isTrue();
    }
  }

  /** Rows a scan node read: those it emitted and those its filter discarded, over all loops. */
  private static double rowsRead(JsonNode node) {
    return (node.path("Actual Rows").asDouble() + node.path("Rows Removed by Filter").asDouble())
        * Math.max(1.0, node.path("Actual Loops").asDouble());
  }

  private static boolean isIndexScan(JsonNode node) {
    String type = node.path("Node Type").asString();
    return type.equals("Index Scan") || type.equals("Index Only Scan");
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

  private static String text(String cursor) {
    return new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
  }

  private static String base64(String text) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(text.getBytes(StandardCharsets.US_ASCII));
  }

  /**
   * PostgreSQL's {@code uuid} order: the 16 bytes compared unsigned, which is the unsigned order of
   * the most and then the least significant half ({@link UUID#compareTo} compares them signed).
   */
  private static int pgCompare(UUID left, UUID right) {
    int high = Long.compareUnsigned(left.getMostSignificantBits(), right.getMostSignificantBits());
    return high != 0
        ? high
        : Long.compareUnsigned(left.getLeastSignificantBits(), right.getLeastSignificantBits());
  }
}
