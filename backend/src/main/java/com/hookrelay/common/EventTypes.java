package com.hookrelay.common;

/**
 * The shared syntax of event types: event ingestion, endpoint subscriptions and the organization
 * audit log's subscription details accept the same values, and {@code docs/openapi.yaml} states the
 * same {@code maxLength} and {@code pattern}. A valid event type never needs percent-encoding in a
 * request path.
 */
public final class EventTypes {

  /** Most characters of an event type. */
  public static final int MAX_LENGTH = 128;

  /**
   * An event type as a regular expression for the whole value: lower-case letters and digits in
   * segments separated by one dot, underscore or hyphen.
   */
  public static final String PATTERN = "[a-z0-9]+([._-][a-z0-9]+)*";

  private EventTypes() {}
}
