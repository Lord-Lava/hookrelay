package com.hookrelay.common.logging;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.MDC;

/**
 * A scope of correlation identifiers in the SLF4J MDC (remediation step R6.2, ADR-022): {@link #of}
 * and {@link #and} put a key, {@link #close} restores exactly the keys this scope put, to the value
 * each had before (removing the ones that had none), so an enclosing scope's keys survive an inner
 * one. Use it in try-with-resources on the thread that logs; the MDC is thread-local.
 *
 * <p>The ECS console format writes every MDC entry as a JSON field of each line, so only
 * identifiers go in: UUIDs, integers, enum names and the fixed loop names, never a URL, header,
 * body, key, secret or customer-provided string. A {@code null} value puts nothing. Pooled threads
 * that run tasks (the delivery workers, the fan-out listeners) additionally clear the whole MDC
 * when a task ends, so nothing outlives the task even if a scope was not closed.
 */
public final class LogContext implements AutoCloseable {

  /** The request's correlation identifier ({@code X-Request-Id}), on request threads. */
  public static final String REQUEST_ID = "requestId";

  /** The authenticated project, on request threads, and the project of a delivery or message. */
  public static final String PROJECT_ID = "projectId";

  /**
   * The HookRelay user ({@code users.id}, never the Keycloak subject or an email) of a console
   * request, set after every console check passed and removed by {@code
   * RequestContextCleanupFilter} when the request ends (step A.2 of {@code docs/AUTH_PLAN.md}).
   */
  public static final String USER_ID = "userId";

  /** The event a log line concerns. */
  public static final String EVENT_ID = "eventId";

  /** The delivery a worker processes. */
  public static final String DELIVERY_ID = "deliveryId";

  /** The endpoint of the delivery a worker processes (an identifier, never its URL). */
  public static final String ENDPOINT_ID = "endpointId";

  /** The lifetime attempt number of the attempt a worker started. */
  public static final String ATTEMPT = "attempt";

  /** The cycle of the attempt a worker started. */
  public static final String CYCLE = "cycle";

  /** The outbox row a publisher or fan-out line concerns. */
  public static final String OUTBOX_ID = "outboxId";

  /** The scheduled loop a line was logged from ({@code outbox}, {@code dispatch}, ...). */
  public static final String LOOP = "loop";

  /** The transactional email message a dispatch line concerns (never its address or content). */
  public static final String EMAIL_MESSAGE_ID = "emailMessageId";

  private final List<Previous> previous = new ArrayList<>(4);
  private boolean closed;

  private LogContext() {}

  /** Opens a scope with {@code key} set to {@code value}; nothing is put for a null value. */
  public static LogContext of(String key, Object value) {
    return new LogContext().and(key, value);
  }

  /** Adds {@code key} to this scope; nothing is put for a null value. */
  public LogContext and(String key, Object value) {
    if (closed) {
      throw new IllegalStateException("The log context is closed");
    }
    if (value != null) {
      previous.add(new Previous(key, MDC.get(key)));
      MDC.put(key, value.toString());
    }
    return this;
  }

  /** Restores the keys this scope put, the last one first. Idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (int index = previous.size() - 1; index >= 0; index--) {
      Previous entry = previous.get(index);
      if (entry.value() == null) {
        MDC.remove(entry.key());
      } else {
        MDC.put(entry.key(), entry.value());
      }
    }
  }

  /** A key this scope put and the value it had before. */
  private record Previous(String key, String value) {}
}
