package com.hookrelay.delivery.domain;

/**
 * Delivery-level reason codes written by the delivery engine itself, as opposed to the attempt
 * classifications of the transport ({@code HTTP_5XX}, {@code TLS_FAILURE}, ...). They appear in
 * {@code deliveries.last_error_code} and, for some, {@code delivery_attempts.error_code}. The set
 * is bounded so that it can become a metric tag (ruling X-04).
 */
public final class DeliveryErrorCodes {

  /** The cycle's attempt budget is used: its last attempt failed retryably (R4.1). */
  public static final String RETRY_EXHAUSTED = "RETRY_EXHAUSTED";

  /**
   * No retry fits before the cycle deadline (minus the scheduling margin), or the deadline passed
   * while the delivery was queued.
   */
  public static final String RETRY_HORIZON_EXPIRED = "RETRY_HORIZON_EXPIRED";

  /** The worker's lease expired before its attempt reported a result. */
  public static final String LEASE_EXPIRED = "LEASE_EXPIRED";

  /** The cycle deadline passed while the endpoint was disabled (R3.3). */
  public static final String ENDPOINT_DISABLED_HORIZON_EXPIRED =
      "ENDPOINT_DISABLED_HORIZON_EXPIRED";

  /** The endpoint was deleted (R3.3). */
  public static final String ENDPOINT_DELETED = "ENDPOINT_DELETED";

  /** The attempt was still running when the transport's total deadline expired (R3.1). */
  public static final String TOTAL_DEADLINE_EXCEEDED = "TOTAL_DEADLINE_EXCEEDED";

  /** No worker could take a claimed delivery; it was handed back without an attempt (R3.1). */
  public static final String WORKER_SATURATED = "WORKER_SATURATED";

  /**
   * A claim had less of its lease left than the longest attempt needs when its attempt was about to
   * start (slow preparation); it was handed back without an attempt (CodeRabbit PR #26 B8).
   */
  public static final String LEASE_BUDGET_EXHAUSTED = "LEASE_BUDGET_EXHAUSTED";

  /** A connect, TLS handshake, read or connection-pool timeout (R2.2). */
  public static final String TIMEOUT = "TIMEOUT";

  /**
   * Preflight: the signing secret is undecryptable, signing is unconfigured, or signing rejected
   * the secret; the claim is released for a retry without an attempt (R1.5).
   */
  public static final String SIGNING_UNAVAILABLE = "SIGNING_UNAVAILABLE";

  /** Preflight: the frozen fan-out body is missing; the delivery can never be sent (R1.5). */
  public static final String FANOUT_BODY_MISSING = "FANOUT_BODY_MISSING";

  /** Preflight: any other failure, such as an endpoint deleted after the claim (R1.5). */
  public static final String PREFLIGHT_FAILED = "PREFLIGHT_FAILED";

  private DeliveryErrorCodes() {}
}
