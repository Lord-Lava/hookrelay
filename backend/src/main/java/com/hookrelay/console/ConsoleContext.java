package com.hookrelay.console;

import java.util.Optional;

/**
 * The {@link ConsoleCaller} of the console request running on this thread (the pattern of {@code
 * auth.TenantContext}). It lives for one request only: {@code RequestContextCleanupFilter} clears
 * it in a {@code finally} that wraps every request, because Spring MVC skips {@code
 * afterCompletion} for an interceptor whose {@code preHandle} threw (decision D-A17), and the
 * API-key admission filter clears it again before it authenticates a machine request.
 */
public final class ConsoleContext {

  private static final ThreadLocal<ConsoleCaller> CURRENT = new ThreadLocal<>();

  private ConsoleContext() {}

  public static void set(ConsoleCaller caller) {
    CURRENT.set(caller);
  }

  /** The caller of the current console request, or empty outside one. */
  public static Optional<ConsoleCaller> current() {
    return Optional.ofNullable(CURRENT.get());
  }

  /**
   * The caller of the current console request.
   *
   * @throws IllegalStateException outside a console request: a wiring fault, since every console
   *     handler runs after the interceptor that sets the caller
   */
  public static ConsoleCaller require() {
    ConsoleCaller caller = CURRENT.get();
    if (caller == null) {
      throw new IllegalStateException("Console context is not available for this request");
    }
    return caller;
  }

  public static void clear() {
    CURRENT.remove();
  }
}
