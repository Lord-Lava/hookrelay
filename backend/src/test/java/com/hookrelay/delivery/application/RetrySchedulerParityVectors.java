package com.hookrelay.delivery.application;

import com.hookrelay.delivery.domain.AttemptOutcome;
import com.hookrelay.delivery.transport.TransportException;
import com.hookrelay.delivery.transport.TransportResult;
import java.io.IOException;
import java.io.Serial;
import java.io.UncheckedIOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.stream.Collectors;

/**
 * Generates the retry parity fixtures of the marketing site's simulation engine from the real
 * {@link RetryScheduler}, {@link RetryPolicyProperties}, {@link TransportResult} and {@link
 * TransportException} (maintainer decision 163). {@link RetrySchedulerParityTest} regenerates both
 * fixtures in memory and fails when a committed fixture differs by a single byte, so a behaviour or
 * source change that leaves them stale fails the build.
 *
 * <p>{@code retry-scheduler-vectors.json} keeps the format of the marketing site's copy ({@code
 * marketing-site/src/sim/parity/}): the same three policies, the same input grid and the jitter
 * draw forced to its lowest and highest value, one vector per line, and the SHA-256 of the two
 * sources. Its {@code ref} is always {@code main}: this copy describes the tree it is committed in
 * (the site's copy names its pinned tag instead). {@code retry-classification-vectors.json} records
 * how the attempt of an HTTP status from 100 to 599 and of the three transport failures the engine
 * simulates is classified; the site does not consume it yet.
 *
 * <p>Regenerate both after a reviewed change to the retry rules, from {@code backend/} with a JDK
 * 25 ({@code docs/testing.md}, "Retry parity fixtures"):
 *
 * <pre>{@code
 * ./gradlew testClasses
 * java -cp build/classes/java/main:build/classes/java/test \
 *     com.hookrelay.delivery.application.RetrySchedulerParityVectors
 * }</pre>
 */
final class RetrySchedulerParityVectors {

  /** Resource directory of both fixtures, relative to {@code backend/}. */
  static final Path FIXTURE_DIRECTORY =
      Path.of("src/test/resources/com/hookrelay/delivery/application");

  static final String SCHEDULER_FIXTURE = "retry-scheduler-vectors.json";

  static final String CLASSIFICATION_FIXTURE = "retry-classification-vectors.json";

  /** The sources whose SHA-256 the scheduler fixture records, relative to {@code backend/}. */
  static final Map<String, Path> SOURCES =
      Map.of(
          "RetryScheduler.java",
          Path.of("src/main/java/com/hookrelay/delivery/application/RetryScheduler.java"),
          "RetryPolicyProperties.java",
          Path.of("src/main/java/com/hookrelay/delivery/application/RetryPolicyProperties.java"));

  /** The scheduler fixture's {@code ref}: the tree it is committed in, never a release tag. */
  static final String REF = "main";

  /** The policies of the grid, by fixture name, in fixture order. */
  static final Map<String, RetryPolicyProperties> POLICIES = policies();

  static final List<String> SCHEDULER_COLUMNS =
      List.of(
          "policy",
          "cycleAttempt",
          "retryAfterSeconds",
          "now",
          "deadline",
          "draw",
          "nextAttemptAt");

  private static final Integer[] RETRY_AFTERS = {null, -5, 0, 20, 7200};
  private static final double[] NOWS = {0, 3.5, 99.25, 110, 119.5, 120, 86000};
  private static final double[] DEADLINES = {120, 86400};

  /** Statuses the engine accepts (its {@code classify}). */
  static final int LOWEST_STATUS = 100;

  static final int HIGHEST_STATUS = 599;

  private RetrySchedulerParityVectors() {}

  /**
   * A {@link Random} whose bounded draw always returns its lowest or its highest value; any other
   * draw fails, so a scheduler that changes how it draws cannot make the fixtures random.
   */
  static final class Extreme extends Random {
    @Serial private static final long serialVersionUID = 1L;

    private final boolean high;

    Extreme(boolean high) {
      super(0);
      this.high = high;
    }

    @Override
    public long nextLong(long origin, long bound) {
      return high ? bound - 1 : origin;
    }

    @Override
    protected int next(int bits) {
      throw new UnsupportedOperationException(
          "RetryScheduler must draw with nextLong(origin, bound); update the parity generators");
    }
  }

  /** Writes both fixtures; run from {@code backend/}. */
  public static void main(String[] args) throws IOException {
    Files.writeString(
        FIXTURE_DIRECTORY.resolve(SCHEDULER_FIXTURE), schedulerFixture(), StandardCharsets.UTF_8);
    Files.writeString(
        FIXTURE_DIRECTORY.resolve(CLASSIFICATION_FIXTURE),
        classificationFixture(),
        StandardCharsets.UTF_8);
  }

  /** The scheduler fixture, as the marketing site's generator formats it. */
  static String schedulerFixture() {
    Map<String, Object> head = new LinkedHashMap<>();
    head.put(
        "$comment",
        "Generated by RetrySchedulerParityVectors (backend test sources):"
            + " RetryScheduler.nextAttemptAt with the jitter draw forced low and high;"
            + " RetrySchedulerParityTest fails the build when it is stale; do not edit.");
    head.put("ref", REF);
    Map<String, Object> sources = new LinkedHashMap<>();
    sources.put("RetryScheduler.java", sha256(SOURCES.get("RetryScheduler.java")));
    sources.put("RetryPolicyProperties.java", sha256(SOURCES.get("RetryPolicyProperties.java")));
    head.put("sources", sources);
    Map<String, Object> policies = new LinkedHashMap<>();
    POLICIES.forEach((name, policy) -> policies.put(name, policyJson(policy)));
    head.put("policies", policies);
    head.put("columns", SCHEDULER_COLUMNS);
    return withRows(head, schedulerVectors());
  }

  /** One JSON array per grid point and draw, in grid order. */
  static List<String> schedulerVectors() {
    List<String> vectors = new ArrayList<>();
    POLICIES.forEach((name, policy) -> {
      for (int attempt = 1; attempt <= policy.schedule().size() + 2; attempt += 1) {
        for (Integer retryAfter : RETRY_AFTERS) {
          for (double now : NOWS) {
            for (double deadline : DEADLINES) {
              if (now > deadline) {
                continue;
              }
              for (boolean high : new boolean[] {false, true}) {
                RetryScheduler scheduler = new RetryScheduler(policy, new Extreme(high));
                Instant at =
                    scheduler.nextAttemptAt(attempt, retryAfter, instant(now), instant(deadline));
                vectors.add(
                    String.format(
                        Locale.ROOT,
                        "[\"%s\",%d,%s,%s,%s,\"%s\",%s]",
                        name,
                        attempt,
                        retryAfter == null ? "null" : retryAfter.toString(),
                        number(now),
                        number(deadline),
                        high ? "high" : "low",
                        at == null ? "null" : number(seconds(at))));
              }
            }
          }
        }
      }
    });
    return vectors;
  }

  /**
   * The classification fixture: the status ranges of {@link TransportResult#errorCodeOf(int)} and
   * {@link TransportResult#outcomeOf(int)}, and the transport failures the engine simulates (a
   * response timeout, the total deadline, a reset connection) as the worker classifies them.
   */
  static String classificationFixture() {
    Map<String, Object> head = new LinkedHashMap<>();
    head.put(
        "$comment",
        "Generated by RetrySchedulerParityVectors (backend test sources): the attempt"
            + " classification of TransportResult and TransportException; RetrySchedulerParityTest"
            + " fails the build when it is stale; do not edit.");
    head.put("statusColumns", List.of("fromStatus", "toStatus", "errorCode", "outcome"));
    head.put("statuses", statusRanges());
    head.put("failureColumns", List.of("errorCode", "outcome"));
    List<Object> failures = new ArrayList<>();
    for (TransportException failure :
        List.of(
            TransportException.classify("parity", new SocketTimeoutException("parity")),
            TransportException.deadlineExceeded("parity", null),
            TransportException.classify("parity", new SocketException("Connection reset")))) {
      failures.add(
          new Row(
              List.of(
                  failure.failureCategory(),
                  (failure.isPermanent()
                          ? AttemptOutcome.PERMANENT_FAILURE
                          : AttemptOutcome.RETRYABLE_FAILURE)
                      .name())));
    }
    head.put("failures", failures);
    return render(head, "") + "\n";
  }

  /**
   * Maximal runs of statuses with the same error code and outcome, as [from, to, code, outcome].
   */
  private static List<Object> statusRanges() {
    List<Object> ranges = new ArrayList<>();
    int from = LOWEST_STATUS;
    for (int status = LOWEST_STATUS + 1; status <= HIGHEST_STATUS + 1; status += 1) {
      if (status > HIGHEST_STATUS || !sameClass(status, from)) {
        List<Object> range = new ArrayList<>();
        range.add(from);
        range.add(status - 1);
        range.add(TransportResult.errorCodeOf(from));
        range.add(TransportResult.outcomeOf(from).name());
        ranges.add(new Row(range));
        from = status;
      }
    }
    return ranges;
  }

  private static boolean sameClass(int status, int other) {
    return Objects.equals(TransportResult.errorCodeOf(status), TransportResult.errorCodeOf(other))
        && TransportResult.outcomeOf(status) == TransportResult.outcomeOf(other);
  }

  private static Map<String, RetryPolicyProperties> policies() {
    Map<String, RetryPolicyProperties> policies = new LinkedHashMap<>();
    List<Duration> odd =
        List.of(Duration.ofSeconds(11), Duration.ofSeconds(7), Duration.ofSeconds(3));
    policies.put("default", RetryPolicyProperties.defaults());
    policies.put(
        "odd-steps-no-margin",
        new RetryPolicyProperties(
            odd, Duration.ofSeconds(120), Duration.ofSeconds(30), Duration.ZERO, "parity"));
    policies.put(
        "odd-steps-margin",
        new RetryPolicyProperties(
            odd,
            Duration.ofSeconds(120),
            Duration.ofSeconds(30),
            Duration.ofSeconds(10),
            "parity"));
    return Collections.unmodifiableMap(policies);
  }

  private static Map<String, Object> policyJson(RetryPolicyProperties policy) {
    Map<String, Object> json = new LinkedHashMap<>();
    json.put("scheduleSeconds", policy.schedule().stream().map(Duration::toSeconds).toList());
    json.put("cycleHorizonSeconds", policy.cycleHorizon().toSeconds());
    json.put("maxRetryAfterSeconds", policy.maxRetryAfter().toSeconds());
    json.put("deadlineMarginSeconds", policy.deadlineMargin().toSeconds());
    json.put("maxAttempts", policy.maxAttempts());
    return json;
  }

  /** {@code head} with a {@code vectors} member of one row per line, as the site's generator. */
  private static String withRows(Map<String, Object> head, List<String> rows) {
    String rendered = render(head, "");
    return rendered.substring(0, rendered.length() - "\n}".length())
        + ",\n \"vectors\": [\n  "
        + String.join(",\n  ", rows)
        + "\n ]\n}\n";
  }

  /** A fixture row, rendered on one line like the scheduler fixture's vectors. */
  private record Row(List<?> cells) {}

  /**
   * JSON of strings, integers, null, lists and maps, as JavaScript's JSON.stringify(v, null, 1); a
   * {@link Row} stays on one line.
   */
  private static String render(Object value, String indent) {
    return switch (value) {
      case null -> "null";
      case String text -> quote(text);
      case Integer number -> number.toString();
      case Long number -> number.toString();
      case Row row ->
          row.cells().stream()
              .map(cell -> render(cell, ""))
              .collect(Collectors.joining(",", "[", "]"));
      case List<?> list when list.isEmpty() -> "[]";
      case List<?> list -> {
        String inner = indent + " ";
        List<String> items = list.stream().map(item -> inner + render(item, inner)).toList();
        yield "[\n" + String.join(",\n", items) + "\n" + indent + "]";
      }
      case Map<?, ?> map when map.isEmpty() -> "{}";
      case Map<?, ?> map -> {
        String inner = indent + " ";
        List<String> members = new ArrayList<>();
        map.forEach((key, member) ->
            members.add(inner + quote((String) key) + ": " + render(member, inner)));
        yield "{\n" + String.join(",\n", members) + "\n" + indent + "}";
      }
      default -> throw new IllegalArgumentException("unsupported JSON value " + value.getClass());
    };
  }

  private static String quote(String text) {
    if (!text.chars().allMatch(c -> c >= 0x20 && c < 0x7f && c != '"' && c != '\\')) {
      throw new IllegalArgumentException("fixture strings are plain ASCII without escapes");
    }
    return '"' + text + '"';
  }

  /** The SHA-256 of a file, as {@code shasum -a 256} prints it. */
  static String sha256(Path file) {
    try {
      return HexFormat.of()
          .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + file + "; run from backend/", e);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable", e);
    }
  }

  /** Seconds since the epoch, fractional part kept, as an instant. */
  static Instant instant(double seconds) {
    long whole = (long) Math.floor(seconds);
    return Instant.ofEpochSecond(whole, Math.round((seconds - whole) * 1e9));
  }

  /** An instant as seconds since the epoch, fractional part kept. */
  static double seconds(Instant at) {
    return at.getEpochSecond() + at.getNano() / 1e9;
  }

  /**
   * A number as JavaScript prints it: a whole number without a fraction, otherwise its shortest
   * decimal, which Java prints the same way only from 1e-3 to 1e7 (outside, it uses an exponent).
   */
  private static String number(double value) {
    if (value == Math.rint(value)) {
      return Long.toString((long) value);
    }
    if (Math.abs(value) < 1e-3 || Math.abs(value) >= 1e7) {
      throw new IllegalArgumentException(value + " would not print as JavaScript prints it");
    }
    return Double.toString(value);
  }
}
