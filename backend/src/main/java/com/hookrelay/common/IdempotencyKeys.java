package com.hookrelay.common;

/**
 * The shared syntax of {@code Idempotency-Key} request headers: event ingestion and delivery replay
 * accept the same keys, and {@code docs/openapi.yaml} states the same {@code maxLength} and {@code
 * pattern}.
 */
public final class IdempotencyKeys {

  /** Most characters of a key. */
  public static final int MAX_LENGTH = 128;

  /** The characters a key may consist of, as a regular expression for the whole key. */
  public static final String CHARACTERS = "[A-Za-z0-9._:-]+";

  private IdempotencyKeys() {}
}
