package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.transport.TransportResult;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Parity of the marketing site's simulation engine with the backend's retry rules (maintainer
 * decision 163, Java side). The canonical fixtures live next to this class in the test resources;
 * {@link RetrySchedulerParityVectors} generates them from the real {@link RetryScheduler}, {@link
 * RetryPolicyProperties}, {@link TransportResult} and {@code TransportException}.
 *
 * <p>Stale expectations fail here, in normal CI: a committed fixture that differs from what the
 * real code produces now (a changed rule, a changed source hash, a hand edit, a dropped vector)
 * fails the regeneration tests, and every vector is replayed through the real scheduler under the
 * policies the fixture records, independently of the generator's grid and rendering. The error
 * codes' {@code Retried} column, which the engine reads from {@code docs/openapi.yaml}, is pinned
 * by {@code DeliveryErrorCodeContractTest}. Nothing here runs at the marketing site's run or build
 * time; the site keeps its own copy, its TypeScript parity tests and its source-hash tripwires.
 * Regeneration and the update of the site's copy: {@code docs/testing.md}, "Retry parity fixtures".
 */
class RetrySchedulerParityTest {

  private static final String REGENERATE =
      "regenerate after review: from backend/, ./gradlew testClasses && java -cp"
          + " build/classes/java/main:build/classes/java/test"
          + " com.hookrelay.delivery.application.RetrySchedulerParityVectors"
          + " (docs/testing.md, \"Retry parity fixtures\")";

  private static final JsonMapper JSON = JsonMapper.builder().build();

  private static String schedulerText;
  private static String classificationText;

  /** The size of the grid, which the site's generator must keep in step. */
  private static final int VECTOR_COUNT = 2470;

  private static JsonNode scheduler;
  private static Map<String, RetryPolicyProperties> policies;
  private static List<Vector> vectors;

  /** One scheduler vector: a call of {@code nextAttemptAt} and its result, null when none fits. */
  record Vector(
      String policy,
      int cycleAttempt,
      Integer retryAfterSeconds,
      double now,
      double deadline,
      boolean high,
      Double nextAttemptAt) {

    RetryPolicyProperties properties() {
      return policies.get(policy);
    }

    /** The instant no retry may pass: the deadline minus the policy's margin. */
    double latest() {
      return deadline - properties().deadlineMargin().toSeconds();
    }

    long stepSeconds() {
      List<Duration> schedule = properties().schedule();
      return schedule.get(Math.min(cycleAttempt, schedule.size()) - 1).toSeconds();
    }

    boolean sameInputs(Vector other) {
      return policy.equals(other.policy)
          && cycleAttempt == other.cycleAttempt
          && Objects.equals(retryAfterSeconds, other.retryAfterSeconds)
          && now == other.now
          && deadline == other.deadline;
    }

    @Override
    public String toString() {
      return "%s attempt %d retry-after %s now %s deadline %s %s"
          .formatted(policy, cycleAttempt, retryAfterSeconds, now, deadline, high ? "high" : "low");
    }
  }

  @BeforeAll
  static void readFixtures() throws IOException {
    schedulerText = resource(RetrySchedulerParityVectors.SCHEDULER_FIXTURE);
    classificationText = resource(RetrySchedulerParityVectors.CLASSIFICATION_FIXTURE);
    scheduler = JSON.readTree(schedulerText);
    policies = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> policy : scheduler.get("policies").properties()) {
      JsonNode recorded = policy.getValue();
      List<Duration> schedule = new ArrayList<>();
      recorded.get("scheduleSeconds").forEach(step -> schedule.add(duration(step)));
      policies.put(
          policy.getKey(),
          new RetryPolicyProperties(
              schedule,
              duration(recorded.get("cycleHorizonSeconds")),
              duration(recorded.get("maxRetryAfterSeconds")),
              duration(recorded.get("deadlineMarginSeconds")),
              "parity"));
    }
    vectors = new ArrayList<>();
    for (JsonNode row : scheduler.get("vectors")) {
      vectors.add(
          new Vector(
              row.get(0).asString(),
              row.get(1).asInt(),
              row.get(2).isNull() ? null : row.get(2).asInt(),
              row.get(3).asDouble(),
              row.get(4).asDouble(),
              switch (row.get(5).asString()) {
                case "low" -> false;
                case "high" -> true;
                default -> throw new IllegalStateException("draw of " + row);
              },
              row.get(6).isNull() ? null : row.get(6).asDouble()));
    }
  }

  // ==================== STALENESS TESTS ====================

  @Test
  void givenCommittedSchedulerFixture_whenRegeneratedFromRetryScheduler_thenIdenticalBytes() {
    // When
    String regenerated = RetrySchedulerParityVectors.schedulerFixture();

    // Then
    assertThat(firstDifference(schedulerText, regenerated))
        .as("retry-scheduler-vectors.json is stale; " + REGENERATE)
        .isEmpty();
  }

  @Test
  void givenCommittedClassificationFixture_whenRegeneratedFromTransport_thenIdenticalBytes() {
    // When
    String regenerated = RetrySchedulerParityVectors.classificationFixture();

    // Then
    assertThat(firstDifference(classificationText, regenerated))
        .as("retry-classification-vectors.json is stale; " + REGENERATE)
        .isEmpty();
  }

  @Test
  void givenSchedulerFixtureSources_whenHashedFromTheBackendSources_thenTheSame() {
    // Given
    JsonNode recorded = scheduler.get("sources");

    // When / Then: a change to either source needs a reviewed regeneration (and, on the site, a
    // re-port at the next contract pin)
    assertThat(recorded.propertyNames())
        .containsExactlyInAnyOrderElementsOf(RetrySchedulerParityVectors.SOURCES.keySet());
    RetrySchedulerParityVectors.SOURCES.forEach((name, path) ->
        assertThat(recorded.get(name).asString())
            .as("SHA-256 of %s; %s", path, REGENERATE)
            .isEqualTo(RetrySchedulerParityVectors.sha256(path)));
  }

  // ==================== SCHEDULER REPLAY TESTS ====================

  @Test
  void givenSchedulerVectors_whenReplayedThroughRetryScheduler_thenEveryNextAttemptMatches() {
    // Given
    assertThat(vectors)
        .as(
            "a grid change must be mirrored in"
                + " marketing-site/tools/sim-parity/RetrySchedulerVectors.java")
        .hasSize(VECTOR_COUNT);
    List<String> mismatches = new ArrayList<>();

    // When
    for (Vector vector : vectors) {
      RetryScheduler subject =
          new RetryScheduler(
              vector.properties(), new RetrySchedulerParityVectors.Extreme(vector.high()));
      Double actual = seconds(nextAttemptAt(subject, vector));
      if (!Objects.equals(actual, vector.nextAttemptAt())) {
        mismatches.add(vector + ": " + actual + " instead of " + vector.nextAttemptAt());
      }
    }

    // Then
    assertThat(mismatches).as(REGENERATE).isEmpty();
  }

  @Test
  void givenSeededRandom_whenEveryVectorInputIsReplayed_thenTheResultLiesWithinItsDrawBounds() {
    // Given: a fixed seed, so a failure reproduces
    Random seeded = new Random(163);
    List<String> outside = new ArrayList<>();

    // When
    for (int index = 0; index + 1 < vectors.size(); index += 2) {
      Vector low = vectors.get(index);
      Vector high = vectors.get(index + 1);
      assertThat(low.high()).as("vector %d is the low draw", index).isFalse();
      assertThat(high.high()).as("vector %d is the high draw", index + 1).isTrue();
      assertThat(low.sameInputs(high)).as("vectors %d and %d pair up", index, index + 1).isTrue();
      Double actual = seconds(nextAttemptAt(new RetryScheduler(low.properties(), seeded), low));
      boolean within =
          actual == null
              ? low.nextAttemptAt() == null
              : low.nextAttemptAt() != null
                  && actual >= low.nextAttemptAt()
                  && actual <= high.nextAttemptAt();
      if (!within) {
        outside.add(low + ": " + actual);
      }
    }

    // Then
    assertThat(outside).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("cases")
  void givenSchedulerFixture_whenScannedForAParityCase_thenSomeVectorExercisesIt(
      String name, Predicate<Vector> exercises) {
    // When
    long count = vectors.stream().filter(exercises).count();

    // Then: a regenerated grid cannot silently drop a case the engine relies on
    assertThat(count).as(name).isPositive();
  }

  static Stream<Arguments> cases() {
    return Stream.of(
        Arguments.of(
            "the low and the high draw differ",
            (Predicate<Vector>)
                v ->
                    v.high()
                        && v.nextAttemptAt() != null
                        && vectors.stream()
                            .anyMatch(o ->
                                !o.high()
                                    && o.sameInputs(v)
                                    && o.nextAttemptAt() != null
                                    && o.nextAttemptAt() < v.nextAttemptAt())),
        Arguments.of(
            "no retry fits: the deadline minus the margin is not after now",
            (Predicate<Vector>) v -> v.now() >= v.latest() && v.nextAttemptAt() == null),
        Arguments.of(
            "the boundary itself: now equals the deadline minus the margin",
            (Predicate<Vector>) v -> v.now() == v.latest()),
        Arguments.of(
            "just inside the boundary: clamped to the deadline minus the margin",
            (Predicate<Vector>)
                v ->
                    v.now() < v.latest()
                        && v.nextAttemptAt() != null
                        && v.nextAttemptAt() == v.latest()),
        Arguments.of(
            "a positive deadline margin",
            (Predicate<Vector>) v -> v.properties().deadlineMargin().isPositive()),
        Arguments.of(
            "no deadline margin",
            (Predicate<Vector>) v -> v.properties().deadlineMargin().isZero()),
        Arguments.of(
            "a non-positive Retry-After",
            (Predicate<Vector>) v -> v.retryAfterSeconds() != null && v.retryAfterSeconds() <= 0),
        Arguments.of(
            "a Retry-After longer than the step and within the bound",
            (Predicate<Vector>)
                v ->
                    v.retryAfterSeconds() != null
                        && v.retryAfterSeconds() > v.stepSeconds() * 3 / 2
                        && v.retryAfterSeconds() <= v.properties().maxRetryAfter().toSeconds()),
        Arguments.of(
            "a Retry-After beyond the policy's bound",
            (Predicate<Vector>)
                v ->
                    v.retryAfterSeconds() != null
                        && v.retryAfterSeconds() > v.properties().maxRetryAfter().toSeconds()
                        && v.nextAttemptAt() != null
                        && v.nextAttemptAt() < v.latest()),
        Arguments.of(
            "the last retry the attempt budget allows",
            (Predicate<Vector>) v -> v.cycleAttempt() == v.properties().maxAttempts() - 1),
        Arguments.of(
            "an attempt past the schedule repeats its last step",
            (Predicate<Vector>) v -> v.cycleAttempt() > v.properties().schedule().size()),
        Arguments.of("a fractional now", (Predicate<Vector>) v -> v.now() != Math.rint(v.now())));
  }

  // ==================== POLICY TESTS ====================

  @Test
  void givenFixturePolicies_whenComparedWithRetryPolicyProperties_thenEveryLimitMatches() {
    // Given
    JsonNode recorded = scheduler.get("policies");

    // When / Then: the default policy is the released one, the generator's policies are the
    // recorded ones, and the attempt cap is the schedule plus the first attempt, as the policy
    // provider persists it
    assertThat(policies.get("default"))
        .usingRecursiveComparison()
        .ignoringFields("policyVersion")
        .isEqualTo(RetryPolicyProperties.defaults());
    assertThat(policies.keySet())
        .containsExactlyElementsOf(RetrySchedulerParityVectors.POLICIES.keySet());
    policies.forEach((name, properties) -> {
      assertThat(properties)
          .as(name)
          .usingRecursiveComparison()
          .ignoringFields("policyVersion")
          .isEqualTo(RetrySchedulerParityVectors.POLICIES.get(name));
      assertThat(recorded.get(name).get("maxAttempts").asInt())
          .as("attempt cap of %s", name)
          .isEqualTo(new RetryScheduler(properties).maxAttempts())
          .isEqualTo(new DeliveryPolicyProvider(properties).current().maxAttempts())
          .isEqualTo(properties.schedule().size() + 1);
    });
  }

  // ==================== CLASSIFICATION TESTS ====================

  @Test
  void givenEveryStatusFrom100To599_whenClassifiedByTransportResult_thenItsFixtureRangeAgrees() {
    // Given
    JsonNode statuses = JSON.readTree(classificationText).get("statuses");
    List<String> mismatches = new ArrayList<>();
    int expectedFrom = RetrySchedulerParityVectors.LOWEST_STATUS;

    // When: the ranges tile 100..599 and each status agrees with its range
    for (JsonNode range : statuses) {
      int from = range.get(0).asInt();
      int to = range.get(1).asInt();
      String code = range.get(2).isNull() ? null : range.get(2).asString();
      AttemptOutcome outcome = AttemptOutcome.valueOf(range.get(3).asString());
      assertThat(from).as("ranges are contiguous").isEqualTo(expectedFrom);
      for (int status = from; status <= to; status += 1) {
        if (!Objects.equals(TransportResult.errorCodeOf(status), code)
            || TransportResult.outcomeOf(status) != outcome) {
          mismatches.add(
              "%d: %s %s instead of %s %s"
                  .formatted(
                      status,
                      TransportResult.errorCodeOf(status),
                      TransportResult.outcomeOf(status),
                      code,
                      outcome));
        }
      }
      expectedFrom = to + 1;
    }

    // Then
    assertThat(expectedFrom - 1).isEqualTo(RetrySchedulerParityVectors.HIGHEST_STATUS);
    assertThat(mismatches).as(REGENERATE).isEmpty();
  }

  // ==================== HELPERS ====================

  private static Instant nextAttemptAt(RetryScheduler subject, Vector vector) {
    return subject.nextAttemptAt(
        vector.cycleAttempt(),
        vector.retryAfterSeconds(),
        RetrySchedulerParityVectors.instant(vector.now()),
        RetrySchedulerParityVectors.instant(vector.deadline()));
  }

  private static Duration duration(JsonNode seconds) {
    return Duration.ofSeconds(seconds.asLong());
  }

  private static Double seconds(Instant at) {
    return at == null ? null : RetrySchedulerParityVectors.seconds(at);
  }

  private static String resource(String name) throws IOException {
    try (InputStream input = RetrySchedulerParityTest.class.getResourceAsStream(name)) {
      assertThat(input).as("test resource %s", name).isNotNull();
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** The first line where two texts differ, with its number, or empty when they are equal. */
  private static String firstDifference(String committed, String regenerated) {
    if (committed.equals(regenerated)) {
      return "";
    }
    String[] left = committed.split("\n", -1);
    String[] right = regenerated.split("\n", -1);
    for (int line = 0; line < Math.max(left.length, right.length); line += 1) {
      String a = line < left.length ? left[line] : "<end of file>";
      String b = line < right.length ? right[line] : "<end of file>";
      if (!a.equals(b)) {
        return "line %d: committed %s, regenerated %s".formatted(line + 1, a, b);
      }
    }
    return "line endings differ";
  }
}
