// Parity vectors of the simulation engine (MW.3 review M1, plan 10.1 MW-Q10): runs the backend's
// own RetryScheduler and RetryPolicyProperties, compiled unchanged from the release tag, over a grid
// of inputs with the jitter draw forced to its lowest and highest value, and prints the results as
// JSON. The engine's tests replay every vector through src/sim/engine.ts (test/sim-parity.test.ts).
// Run by tools/sim-parity/generate.sh, which places it in RetryScheduler's package (read from the
// tripwire path) so it can use the package-private constructor that takes a fixed Random; nothing
// here is part of the site build or of the backend.

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

public final class RetrySchedulerVectors {

  /** A Random whose bounded draw always returns its lowest or its highest value. */
  private static final class Extreme extends Random {
    private final boolean high;

    Extreme(boolean high) {
      this.high = high;
    }

    @Override
    public long nextLong(long origin, long bound) {
      return high ? bound - 1 : origin;
    }
  }

  private record Policy(String name, RetryPolicyProperties properties) {}

  public static void main(String[] args) {
    List<Policy> policies = List.of(
        new Policy("default", RetryPolicyProperties.defaults()),
        new Policy("odd-steps-no-margin", new RetryPolicyProperties(
            List.of(Duration.ofSeconds(11), Duration.ofSeconds(7), Duration.ofSeconds(3)),
            Duration.ofSeconds(120), Duration.ofSeconds(30), Duration.ZERO, "parity")),
        new Policy("odd-steps-margin", new RetryPolicyProperties(
            List.of(Duration.ofSeconds(11), Duration.ofSeconds(7), Duration.ofSeconds(3)),
            Duration.ofSeconds(120), Duration.ofSeconds(30), Duration.ofSeconds(10), "parity")));
    Integer[] retryAfters = {null, -5, 0, 20, 7200};
    double[] nows = {0, 3.5, 99.25, 110, 119.5, 120, 86000};
    double[] deadlines = {120, 86400};
    List<String> vectors = new ArrayList<>();
    for (Policy policy : policies) {
      for (int attempt = 1; attempt <= policy.properties().schedule().size() + 2; attempt += 1) {
        for (Integer retryAfter : retryAfters) {
          for (double now : nows) {
            for (double deadline : deadlines) {
              if (now > deadline) continue;
              for (boolean high : new boolean[] {false, true}) {
                RetryScheduler scheduler = new RetryScheduler(policy.properties(), new Extreme(high));
                Instant at = scheduler.nextAttemptAt(attempt, retryAfter, instant(now), instant(deadline));
                vectors.add(String.format(Locale.ROOT,
                    "[\"%s\",%d,%s,%s,%s,\"%s\",%s]",
                    policy.name(), attempt, retryAfter == null ? "null" : retryAfter.toString(), number(now), number(deadline),
                    high ? "high" : "low", at == null ? "null" : number(at.getEpochSecond() + at.getNano() / 1e9)));
              }
            }
          }
        }
      }
    }
    StringBuilder policiesJson = new StringBuilder();
    for (Policy policy : policies) {
      RetryPolicyProperties p = policy.properties();
      if (policiesJson.length() > 0) policiesJson.append(',');
      policiesJson.append(String.format(Locale.ROOT,
          "\"%s\":{\"scheduleSeconds\":[%s],\"cycleHorizonSeconds\":%d,\"maxRetryAfterSeconds\":%d,\"deadlineMarginSeconds\":%d,\"maxAttempts\":%d}",
          policy.name(), String.join(",", p.schedule().stream().map(step -> Long.toString(step.toSeconds())).toList()),
          p.cycleHorizon().toSeconds(), p.maxRetryAfter().toSeconds(), p.deadlineMargin().toSeconds(), p.maxAttempts()));
    }
    System.out.println("{\"policies\":{" + policiesJson + "},\"columns\":[\"policy\",\"cycleAttempt\",\"retryAfterSeconds\",\"now\",\"deadline\",\"draw\",\"nextAttemptAt\"],\"vectors\":[\n" + String.join(",\n", vectors) + "\n]}");
  }

  private static Instant instant(double seconds) {
    long whole = (long) Math.floor(seconds);
    return Instant.ofEpochSecond(whole, Math.round((seconds - whole) * 1e9));
  }

  private static String number(double value) {
    return value == Math.rint(value) ? Long.toString((long) value) : Double.toString(value);
  }
}
