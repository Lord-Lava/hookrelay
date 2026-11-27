package com.hookrelay.delivery.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestReporter;

/**
 * Regression test for the jitter source (remediation step R1.4 finding, ruling X-14, AGENTS.md
 * section 8.3: random jitter, no synchronised retry storms).
 *
 * <p>The pre-v2 configuration obtained {@code ThreadLocalRandom.current()} once, on the thread that
 * built the bean, and the scheduler then drew from it on other threads. A thread that never called
 * {@code current()} itself draws from an uninitialised seed, so the sequence depends only on its
 * thread id: every instance of the application computed the same retry delays (R1.4 measured {@code
 * [5, 7, 9, 10, 6]} in three separate JVMs). Two JVMs are therefore the only honest observation
 * point; this test runs {@link RetryJitterProbe} twice in child JVMs with the test classpath and
 * requires different delay sequences. With 16 draws from 1,801 values, two correctly seeded
 * sequences coincide with probability below 10^-50.
 */
class RetryJitterSourceTest {

  private static final long PROBE_TIMEOUT_SECONDS = 60;

  // ==================== JITTER SOURCE TESTS ====================

  @Test
  void
      givenTwoJvmsBuildingTheProductionScheduler_whenRetriesComputedOnWorkerThreads_thenJitterDiffers(
          TestReporter reporter) throws Exception {
    // Given / When: two application instances compute retry delays on a worker thread
    List<Long> first = probe();
    List<Long> second = probe();
    reporter.publishEntry("first JVM delays (s)", first.toString());
    reporter.publishEntry("second JVM delays (s)", second.toString());

    // Then: the instances do not retry in lockstep, and every delay is in step 4's range
    assertThat(first).hasSize(RetryJitterProbe.SAMPLES);
    assertThat(second).hasSize(RetryJitterProbe.SAMPLES).isNotEqualTo(first);
    assertThat(first).allSatisfy(RetryJitterSourceTest::assertDelay);
    assertThat(second).allSatisfy(RetryJitterSourceTest::assertDelay);
  }

  private static void assertDelay(long delaySeconds) {
    assertThat(delaySeconds).isBetween(900L, 2700L);
  }

  /** Runs the probe in a child JVM (bounded wait) and parses its delay line. */
  private static List<Long> probe() throws IOException, InterruptedException {
    Path java = Path.of(System.getProperty("java.home"), "bin", "java");
    Process process =
        new ProcessBuilder(
                java.toString(),
                "-cp",
                System.getProperty("java.class.path"),
                RetryJitterProbe.class.getName())
            .redirectErrorStream(true)
            .start();
    try {
      if (!process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        throw new AssertionError(
            "jitter probe did not finish within " + PROBE_TIMEOUT_SECONDS + " s");
      }
      String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertThat(process.exitValue()).as("probe exit status; output: %s", output).isZero();
      String line =
          output
              .lines()
              .filter(candidate -> candidate.startsWith(RetryJitterProbe.PREFIX + " "))
              .findFirst()
              .orElseThrow(() -> new AssertionError("no probe line in output: " + output));
      return Arrays.stream(line.substring(RetryJitterProbe.PREFIX.length() + 1).split(" "))
          .map(Long::valueOf)
          .toList();
    } finally {
      process.destroyForcibly();
    }
  }
}
