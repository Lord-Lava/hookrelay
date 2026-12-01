package com.hookrelay.outbox;

/**
 * Test-only access to the statements {@link OutboxStore} issues, for plan checks outside this
 * package (the R5.4 claim-plan benchmark). The store keeps its accessors package-private; this
 * class lives in the test source set only and is never packaged.
 */
public final class OutboxStatements {

  private OutboxStatements() {}

  /** {@code OutboxStore.claimBatch}'s statement; placeholders: batch, owner, lease seconds. */
  public static String claimBatch() {
    return OutboxStore.claimStatement();
  }
}
