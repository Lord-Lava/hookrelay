package com.hookrelay.outbox;

/**
 * Why one outbox row was not marked published (ADR-021, audit L-07). The {@link #code()} is the
 * value stored in {@code outbox_messages.last_error} and the {@code reason} tag of {@code
 * hookrelay.outbox.publish_failures}; the set is closed, so the tag stays bounded.
 */
public enum PublishFailure {
  /** The broker answered {@code basic.nack}, or the channel closed before confirming. */
  NEGATIVE_CONFIRM("negative_confirm"),
  /** The broker returned the mandatory message: no queue is bound to the routing key. */
  UNROUTABLE_RETURN("unroutable_return"),
  /** No confirm arrived before the batch deadline ({@code confirm-timeout-seconds}). */
  CONFIRM_TIMEOUT("confirm_timeout"),
  /** The send itself failed (no connection or channel), or an earlier send of the batch did. */
  SEND_FAILED("send_failed"),
  /** The broker confirmed, but another owner had taken the row before it was marked published. */
  LEASE_LOST("lease_lost");

  private final String code;

  PublishFailure(String code) {
    this.code = code;
  }

  public String code() {
    return code;
  }
}
