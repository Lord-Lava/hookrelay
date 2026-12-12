package com.hookrelay.testsupport;

/** JUnit tag names used across the test suite ({@code @Tag(Tags.E2E)}). */
public final class Tags {

  /**
   * Tests that need the loopback TLS receiver and Docker-backed infrastructure end to end. R0.3
   * wires the corresponding Gradle task.
   */
  public static final String E2E = "e2e";

  /**
   * Capacity benchmarks (remediation step R5.4, {@code docs/capacity/README.md}). Only the Gradle
   * {@code bench} task runs them; {@code test}, {@code e2eTest} and therefore {@code check} exclude
   * them, because their timings depend on the machine.
   */
  public static final String BENCH = "bench";

  /**
   * Failure-injection scenarios of remediation step R9.1 ({@code com.hookrelay.resilience}, {@code
   * docs/verification/FAILURE_INJECTION_EVIDENCE.md}). A marker only: the tag selects no Gradle
   * task, so these tests run in {@code test} (and its shards), or in {@code e2eTest} when they also
   * carry {@link #E2E}.
   */
  public static final String FAILURE_INJECTION = "failure-injection";

  private Tags() {}
}
