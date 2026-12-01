package com.hookrelay.endpoint.application;

/**
 * An endpoint already has {@code hookrelay.endpoints.max-subscriptions-per-endpoint} active
 * subscriptions (audit M-26); answered with {@code 409}. The detail carries only the server-side
 * limit.
 */
public class SubscriptionCapacityException extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public SubscriptionCapacityException(int limit) {
    super("Endpoint subscription limit of " + limit + " reached");
  }
}
