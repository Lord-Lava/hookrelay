package com.hookrelay.delivery.execution;

import static org.assertj.core.api.Assertions.assertThat;

import com.hookrelay.testsupport.tls.RecordedRequest;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * End-of-scenario invariants that are not SQL samples (remediation step R3.5): INV-4 (no integrity
 * violation raised or logged by the engine), INV-6 (receiver duplicates are exactly the documented
 * at-least-once window) and INV-7 (webhook HTTP runs on delivery worker threads only).
 */
final class ExecutionInvariants {

  /** Thread name prefix of the production delivery worker pool. */
  static final String WORKER_THREAD_PREFIX = "delivery-worker-";

  /**
   * What PostgreSQL and Spring print for a violated constraint: the translated exception types and
   * the server's "violates ... constraint" message (check, unique, foreign key, not-null).
   */
  private static final Pattern INTEGRITY_VIOLATION =
      Pattern.compile(
          "DataIntegrityViolationException|DuplicateKeyException|violates [a-z -]*constraint");

  private static final int MAX_CAUSE_DEPTH = 32;

  private ExecutionInvariants() {}

  /**
   * INV-4: no exception the engine raised has a {@link DataIntegrityViolationException} in its
   * cause chain, and in fact the engine raised nothing at all.
   */
  static void assertNoEngineFailures(Collection<EngineInstance> instances) {
    for (EngineInstance instance : instances) {
      List<RuntimeException> failures = instance.failures();
      assertThat(failures)
          .as("INV-4 integrity violations raised by %s", instance.instanceId())
          .noneMatch(ExecutionInvariants::isIntegrityViolation);
      assertThat(failures).as("exceptions raised by %s", instance.instanceId()).isEmpty();
    }
  }

  /** INV-4: the captured application output shows no integrity violation from any thread. */
  static void assertNoIntegrityViolationLogged(CharSequence output) {
    assertThat(INTEGRITY_VIOLATION.matcher(output).find())
        .as("INV-4 integrity violation in the captured engine log")
        .isFalse();
  }

  /**
   * INV-6: requests the receiver saw more than once (same {@code webhook-id}) are exactly the
   * deliveries that have an {@code UNKNOWN} attempt.
   *
   * @return how often the receiver saw each delivery id, for the scenario summary
   */
  static Map<String, Long> assertDuplicatesMatchUnknownAttempts(
      List<RecordedRequest> requests, JdbcTemplate jdbc) {
    Map<String, Long> seen =
        requests.stream()
            .map(request -> request.firstHeader("webhook-id").orElse("<missing>"))
            .collect(
                Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));
    Set<String> duplicates =
        seen.entrySet().stream()
            .filter(entry -> entry.getValue() > 1)
            .map(Map.Entry::getKey)
            .collect(Collectors.toCollection(TreeSet::new));
    Set<String> unknown =
        new TreeSet<>(
            jdbc.queryForList(
                "SELECT DISTINCT delivery_id::text FROM delivery_attempts WHERE outcome='UNKNOWN'",
                String.class));
    assertThat(seen).as("every request carries a webhook-id").doesNotContainKey("<missing>");
    assertThat(duplicates)
        .as("INV-6 receiver duplicates versus deliveries with an UNKNOWN attempt")
        .isEqualTo(unknown);
    return seen;
  }

  /**
   * INV-7: at least one send was recorded, and every recorded client-side thread is a delivery
   * worker, never a scheduler thread.
   */
  static void assertSendsOnWorkerThreads(Collection<String> threadNames) {
    assertThat(threadNames)
        .as("INV-7 client-side send threads")
        .isNotEmpty()
        .allSatisfy(name ->
            assertThat(name)
                .startsWith(WORKER_THREAD_PREFIX)
                .doesNotStartWith(EngineInstance.SCHEDULER_THREAD_PREFIX));
  }

  /** Walks at most {@value #MAX_CAUSE_DEPTH} causes, so a cyclic chain cannot loop forever. */
  private static boolean isIntegrityViolation(Throwable failure) {
    Throwable cause = failure;
    for (int depth = 0; cause != null && depth < MAX_CAUSE_DEPTH; depth++) {
      if (cause instanceof DataIntegrityViolationException) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }
}
