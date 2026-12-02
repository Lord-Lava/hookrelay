package com.hookrelay.delivery.execution;

import com.hookrelay.delivery.execution.EngineInstance.Claim;
import com.hookrelay.delivery.execution.EngineInstance.ClaimedRow;
import com.hookrelay.delivery.execution.EngineInstance.Completion;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Evaluates per-poll claim logs of several instances for claim fairness (scenario S6, criterion H2,
 * audit H-09).
 *
 * <p>A poll owes a project a claim when all of the following hold:
 *
 * <ul>
 *   <li>capacity was left over: the poll claimed fewer rows than it had free workers;
 *   <li>the poll's own admission view did not exclude the project (not in {@code
 *       saturatedProjects});
 *   <li>one of the project's endpoints was idle throughout the poll: no delivery of that endpoint
 *       was in flight at any moment of the poll, where "in flight" is widened conservatively from
 *       the start of the claim that took it to the moment its worker returned, after its last
 *       commit;
 *   <li>that endpoint still had work: a later poll claimed one of its deliveries.
 * </ul>
 *
 * <p>If such a poll claimed nothing of the project, the skip is <em>excused</em> when a claim of
 * another instance that overlapped it in time served the same project: the round served the
 * project. This is the claim's documented behaviour under contention (ADR-017): statement 1 ranks a
 * project's oldest heads before statement 2 skips the control rows another claim holds, so of two
 * simultaneous claims the second can come away without the rows the first holds, although the
 * project has further idle endpoints; the next poll claims them. Any other skip is a
 * <em>violation</em>: the project went unserved in a round in which it had due work and capacity
 * existed.
 *
 * <p>Every interval is widened, never narrowed, so the evaluation can only miss an unfair poll, not
 * invent one. All times are {@link System#nanoTime()} of one JVM.
 */
final class ClaimFairness {

  private ClaimFairness() {}

  /**
   * The outcome of one evaluation.
   *
   * @param violations one message per poll that left a project unserved in its round
   * @param excusedSkips polls that skipped a project which an overlapping claim of another instance
   *     served
   * @param pollsWithCapacity polls with free workers left over, to which the rule applied
   */
  record Evaluation(List<String> violations, int excusedSkips, int pollsWithCapacity) {}

  /**
   * Evaluates every poll.
   *
   * @param claims the claim logs of every instance
   * @param completions the worker completions of every instance
   * @param projectOfEndpoint every endpoint of the scenario and its project
   */
  static Evaluation evaluate(
      Collection<Claim> claims,
      Collection<Completion> completions,
      Map<UUID, UUID> projectOfEndpoint) {
    Map<UUID, Long> returnedAt = new HashMap<>();
    completions.forEach(completion ->
        returnedAt.merge(completion.deliveryId(), completion.returnedNanos(), Math::max));
    Map<UUID, List<InFlight>> inFlightByEndpoint = new HashMap<>();
    for (Claim claim : claims) {
      for (ClaimedRow row : claim.claimed()) {
        inFlightByEndpoint
            .computeIfAbsent(row.endpointId(), ignored -> new ArrayList<>())
            .add(
                new InFlight(
                    claim.startNanos(), returnedAt.getOrDefault(row.deliveryId(), Long.MAX_VALUE)));
      }
    }
    Map<UUID, List<UUID>> endpointsByProject =
        projectOfEndpoint.entrySet().stream()
            .collect(
                Collectors.groupingBy(
                    Map.Entry::getValue,
                    LinkedHashMap::new,
                    Collectors.mapping(Map.Entry::getKey, Collectors.toList())));

    List<String> violations = new ArrayList<>();
    int excused = 0;
    int pollsWithCapacity = 0;
    for (Claim poll : claims) {
      int idleWorkers = poll.free() - poll.claimed().size();
      if (idleWorkers <= 0) {
        continue;
      }
      pollsWithCapacity++;
      Set<UUID> served = projects(poll);
      for (Map.Entry<UUID, List<UUID>> entry : endpointsByProject.entrySet()) {
        UUID project = entry.getKey();
        if (served.contains(project) || poll.saturatedProjects().contains(project)) {
          continue;
        }
        Optional<UUID> owed =
            entry.getValue().stream()
                .filter(endpoint ->
                    idleWithWork(inFlightByEndpoint.getOrDefault(endpoint, List.of()), poll))
                .findFirst();
        if (owed.isEmpty()) {
          continue;
        }
        if (servedConcurrently(claims, poll, project)) {
          excused++;
        } else {
          violations.add(
              ("poll of %s at %d left project %s unserved although endpoint %s was idle with due"
                      + " work, %d worker(s) were free and no overlapping claim served it")
                  .formatted(
                      poll.instanceId(), poll.startNanos(), project, owed.get(), idleWorkers));
        }
      }
    }
    return new Evaluation(List.copyOf(violations), excused, pollsWithCapacity);
  }

  private static boolean idleWithWork(List<InFlight> intervals, Claim poll) {
    boolean busy =
        intervals.stream()
            .anyMatch(interval ->
                interval.from() <= poll.endNanos() && interval.until() >= poll.startNanos());
    boolean workLeft = intervals.stream().anyMatch(interval -> interval.from() > poll.endNanos());
    return !busy && workLeft;
  }

  /** Whether a claim of another instance that overlapped {@code poll} claimed {@code project}. */
  private static boolean servedConcurrently(Collection<Claim> claims, Claim poll, UUID project) {
    return claims.stream()
        .filter(other -> !other.instanceId().equals(poll.instanceId()))
        .filter(
            other -> other.startNanos() <= poll.endNanos() && other.endNanos() >= poll.startNanos())
        .anyMatch(other -> projects(other).contains(project));
  }

  private static Set<UUID> projects(Claim claim) {
    return claim.claimed().stream().map(ClaimedRow::projectId).collect(Collectors.toSet());
  }

  /** A delivery's widened in-flight interval. */
  private record InFlight(long from, long until) {}
}
