package com.hookrelay.testsupport;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What each test proved through {@link OpenApiContract} (CodeRabbit PR #35, M8): every assertion
 * that passes records its proof-map key, {@code "<method> <pathTemplate> <status>"}, {@code
 * "x-unmatched-requests <status>"} or {@code "example <component>"}, for the test that is running.
 * {@code ContractEvidenceExtension} (on every Spring integration test) names the running test and
 * checks, after its class, that each test the proof map credits with a status really asserted it.
 *
 * <p>The running test is one value for the whole JVM, so assertions made on other threads count for
 * it as well; this relies on the suite running test methods one at a time (JUnit's default, which
 * the build does not change). An assertion made while no test is named (a unit test without the
 * extension) is not recorded.
 */
public final class ContractEvidence {

  private static final Set<String> RECORDED = ConcurrentHashMap.newKeySet();
  private static volatile String current;

  private ContractEvidence() {}

  /** Names the test whose assertions follow: {@code "<declaring class>#<method>"}. */
  public static void begin(String test) {
    current = test;
  }

  /** Ends the current test. */
  public static void end() {
    current = null;
  }

  /** Whether {@code test} has asserted the proof-map key {@code key}. */
  public static boolean recorded(String test, String key) {
    return RECORDED.contains(test + "\n" + key);
  }

  /** Records that the current test asserted {@code key}; nothing when no test is named. */
  static void record(String key) {
    String test = current;
    if (test != null) {
      RECORDED.add(test + "\n" + key);
    }
  }
}
