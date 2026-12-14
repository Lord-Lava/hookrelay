package com.hookrelay.delivery.transport;

import com.hookrelay.delivery.domain.DeliveryErrorCodes;
import com.hookrelay.security.ssrf.SsrfValidationException;
import java.io.EOFException;
import java.io.InterruptedIOException;
import java.io.Serial;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLPeerUnverifiedException;

/**
 * Thrown when a webhook transport request cannot be sent safely or fails at the transport level.
 * Does not include HTTP response bodies or other potentially sensitive payload data.
 *
 * <p>Exceptions produced at the transport boundary carry an explicit {@link #failureCategory()} and
 * {@link #isPermanent()} flag so consumers (for example the delivery worker) classify the failure
 * once, at the boundary, instead of re-deriving it by walking the cause chain. The category becomes
 * the attempt's {@code error_code} and always matches {@code [A-Z0-9_]{1,80}}.
 *
 * <p>Categories assigned by {@link #classify(String, Throwable)}:
 *
 * <ul>
 *   <li>{@code SSRF_REJECTED} (permanent): the URL or a resolved address violates the outbound
 *       policy.
 *   <li>{@code TLS_FAILURE} (permanent): the server certificate is untrusted or invalid, the
 *       hostname does not match, or the handshake failed on a protocol or cipher negotiation alert.
 *   <li>{@code DNS_FAILURE} (retryable): the hostname did not resolve. The JDK reports NXDOMAIN and
 *       SERVFAIL/EAI_AGAIN with the same exception, so a resolver incident must not dead-letter.
 *   <li>{@code DNS_TIMEOUT}, {@code DNS_INTERRUPTED}, {@code DNS_CAPACITY_UNAVAILABLE} (retryable):
 *       the lookup timed out, was interrupted, or the resolver executor was saturated.
 *   <li>{@code TIMEOUT} (retryable): a connect, TLS handshake, read or connection-pool lease
 *       timeout.
 *   <li>{@code TRANSPORT_FAILURE} (retryable): refused or reset connections, a peer closing during
 *       the handshake, TLS I/O errors after the handshake, missing or malformed responses (also a
 *       response head beyond the transport's header-field or line-length limit), and any other
 *       failure.
 * </ul>
 *
 * <p>{@link #deadlineExceeded(String, Throwable)} assigns {@code TOTAL_DEADLINE_EXCEEDED}
 * (retryable): the transport's total-deadline watchdog aborted the request before the status line
 * arrived. The transport checks for its own abort before calling {@link #classify}, because the
 * abort surfaces as whatever I/O exception the interrupted phase throws.
 *
 * <p>HTTP responses are not exceptions: their codes ({@code HTTP_3XX}, {@code HTTP_4XX}, {@code
 * HTTP_408}, {@code HTTP_429}, {@code HTTP_5XX}) are assigned by the transport's {@code
 * TransportResult}, which also carries {@code TOTAL_DEADLINE_EXCEEDED} when the deadline expired
 * while the body was being read.
 */
public class TransportException extends Exception {

  /** Error code of an attempt that the total-deadline watchdog aborted. */
  public static final String TOTAL_DEADLINE_EXCEEDED = DeliveryErrorCodes.TOTAL_DEADLINE_EXCEEDED;

  /** Error code of a URL or resolved address the outbound SSRF policy rejected (permanent). */
  public static final String SSRF_REJECTED = "SSRF_REJECTED";

  @Serial private static final long serialVersionUID = 1L;

  private final boolean permanent;
  private final String failureCategory;

  public TransportException(String message) {
    this(message, null, false, null);
  }

  public TransportException(String message, Throwable cause) {
    this(message, cause, false, null);
  }

  public TransportException(
      String message, Throwable cause, boolean permanent, String failureCategory) {
    super(message, cause);
    this.permanent = permanent;
    this.failureCategory = failureCategory;
  }

  /** Whether the failure is permanent and must not be retried. */
  public boolean isPermanent() {
    return permanent;
  }

  /** Authoritative failure category assigned at the transport boundary, or {@code null}. */
  public String failureCategory() {
    return failureCategory;
  }

  /**
   * The attempt's total deadline expired before a status line was received. Retryable: the receiver
   * may simply be slow, and the retry policy bounds the cost.
   */
  public static TransportException deadlineExceeded(String message, Throwable cause) {
    return new TransportException(message, cause, false, TOTAL_DEADLINE_EXCEEDED);
  }

  /**
   * Classifies a failure once at the transport boundary, preserving it as the cause.
   *
   * <p>The cause chain is walked from the outermost exception for the decisive rules, first match
   * wins: a {@code TransportException} that already carries a category is inherited; an {@link
   * SsrfValidationException} whose cause is not an {@link UnknownHostException} is {@code
   * SSRF_REJECTED}; an {@link SSLException} is a TLS code (see {@code classifyTls}); an {@link
   * UnknownHostException} is a {@code DNS_*} code. Only when no decisive rule matches anywhere in
   * the chain do the generic rules apply, so a generic {@code IOException} wrapper never hides a
   * certificate, SSRF or DNS cause: any {@link InterruptedIOException} in the chain (socket and
   * HttpClient connect timeouts, connection-request timeouts) is {@code TIMEOUT}; everything else,
   * including every other {@code IOException}, is {@code TRANSPORT_FAILURE}. Both are retryable.
   */
  public static TransportException classify(String message, Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof TransportException transportFailure
          && transportFailure.failureCategory() != null) {
        return new TransportException(
            message, failure, transportFailure.isPermanent(), transportFailure.failureCategory());
      }
      // Registration validation wraps DNS failures to preserve its fail-closed API.
      if (cause instanceof SsrfValidationException
          && !(cause.getCause() instanceof UnknownHostException)) {
        return new TransportException(message, failure, true, SSRF_REJECTED);
      }
      if (cause instanceof SSLException sslFailure) {
        return classifyTls(message, failure, sslFailure);
      }
      if (cause instanceof UnknownHostException) {
        return classifyDns(message, failure, cause);
      }
    }
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof InterruptedIOException) {
        return new TransportException(message, failure, false, "TIMEOUT");
      }
    }
    return new TransportException(message, failure, false, "TRANSPORT_FAILURE");
  }

  /**
   * Certificate and hostname failures, and handshake alerts, are permanent: retrying cannot change
   * the outcome until the receiver is reconfigured. A timeout, a peer closing or resetting the
   * connection during the handshake, and I/O errors after the handshake are retryable.
   */
  private static TransportException classifyTls(
      String message, Throwable failure, SSLException sslFailure) {
    if (sslFailure instanceof SSLPeerUnverifiedException
        || hasCause(sslFailure, SSLPeerUnverifiedException.class)
        || hasCause(sslFailure, CertificateException.class)
        || hasCause(sslFailure, CertPathValidatorException.class)) {
      return new TransportException(message, failure, true, "TLS_FAILURE");
    }
    if (hasCause(sslFailure, InterruptedIOException.class)) {
      return new TransportException(message, failure, false, "TIMEOUT");
    }
    if (sslFailure instanceof SSLHandshakeException) {
      // JSSE reports a peer closing or resetting mid-handshake as SSLHandshakeException with an
      // EOFException or SocketException cause; any other handshake failure is an alert.
      boolean peerClosed =
          hasCause(sslFailure, EOFException.class) || hasCause(sslFailure, SocketException.class);
      return peerClosed
          ? new TransportException(message, failure, false, "TRANSPORT_FAILURE")
          : new TransportException(message, failure, true, "TLS_FAILURE");
    }
    return new TransportException(message, failure, false, "TRANSPORT_FAILURE");
  }

  /** Every resolver failure is retryable; transient causes get a dedicated code. */
  private static TransportException classifyDns(
      String message, Throwable failure, Throwable resolverFailure) {
    if (hasCause(resolverFailure, InterruptedException.class)) {
      return new TransportException(message, failure, false, "DNS_INTERRUPTED");
    }
    if (hasCause(resolverFailure, TimeoutException.class)) {
      return new TransportException(message, failure, false, "DNS_TIMEOUT");
    }
    if (hasCause(resolverFailure, RejectedExecutionException.class)) {
      return new TransportException(message, failure, false, "DNS_CAPACITY_UNAVAILABLE");
    }
    // NXDOMAIN and SERVFAIL/EAI_AGAIN are indistinguishable here; retrying is the safe choice.
    return new TransportException(message, failure, false, "DNS_FAILURE");
  }

  private static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
    for (Throwable cause = failure.getCause(); cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return true;
      }
    }
    return false;
  }
}
