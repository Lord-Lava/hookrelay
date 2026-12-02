package com.hookrelay.testsupport;

/** JUnit tag names used across the test suite ({@code @Tag(Tags.E2E)}). */
public final class Tags {

  /**
   * Tests that need the loopback TLS receiver and Docker-backed infrastructure end to end. R0.3
   * wires the corresponding Gradle task.
   */
  public static final String E2E = "e2e";

  private Tags() {}
}
