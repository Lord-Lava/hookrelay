package com.hookrelay.notification.infrastructure.resend;

import java.util.Objects;

/** The result of one request to Resend: an answer, or why there was none. */
public sealed interface ResendExchange {

  /**
   * Resend answered.
   *
   * @param response the answer
   */
  record Answered(ResendResponse response) implements ResendExchange {

    public Answered {
      Objects.requireNonNull(response, "response");
    }
  }

  /**
   * No answer arrived.
   *
   * @param failure why
   */
  record Unanswered(Failure failure) implements ResendExchange {

    public Unanswered {
      Objects.requireNonNull(failure, "failure");
    }
  }

  /** Why a request got no answer. */
  enum Failure {
    /** Connection refused, host unreachable or unknown: the request was not written. */
    CONNECTION,
    /** The TLS handshake or the certificate check failed: the request was not written. */
    TLS,
    /** The connection was not set up in time: the request was not written. */
    CONNECT_TIMEOUT,
    /** A socket read timeout after the request was written. */
    TIMEOUT,
    /** Any other I/O failure once connected (reset, closed without an answer). */
    CONNECTION_LOST,
    /** The request's total deadline passed; the watchdog cancelled it. */
    DEADLINE
  }
}
