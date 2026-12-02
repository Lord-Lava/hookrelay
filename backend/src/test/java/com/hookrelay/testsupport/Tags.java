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

  private Tags() {}
}
