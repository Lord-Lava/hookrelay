package com.hookrelay.auth.console;

import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSetUnavailableException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The console's {@link JWKSource}: the lookup of Nimbus's {@code JWKSetBasedJWKSource}, except that
 * the refresh for a key ID the cached set lacks runs off the request thread, and the request waits
 * for it at most {@code hookrelay.console.oidc.jwks-unknown-kid-wait} (finding R9.1-D3).
 *
 * <p>{@code JWKSetBasedJWKSource.get} (nimbus-jose-jwt 10.9.1) asks its source twice: for the
 * cached set ({@code noRefresh}), then, when no key matches, for a newer one ({@code
 * referenceComparison} of that set). The second call makes {@code CachingJWKSetSource} fetch on the
 * calling thread while every other caller waits for its lock up to the cache-refresh timeout, so
 * any token naming an unknown key ID held a request thread for up to the JWKS read timeout while
 * the endpoint was slow.
 *
 * <p>Here the first call is unchanged: a cached key, the first fetch after start-up and the fetch
 * after the cache TTL keep Nimbus's behaviour, outage tolerance included. The second runs as one
 * refresh at a time on a virtual thread; concurrent unknown-kid requests share the refresh in
 * flight, so the fetches stay those the rate-limited source allows (at most two per refetch
 * interval) and at most one refresh thread exists. A request the refresh has not answered within
 * the wait fails with {@link JWKSetUnavailableException}, which the console chain answers with its
 * 401. The refresh carries on and caches what it fetched, so a key Keycloak rotated in validates on
 * the client's retry.
 */
final class BoundedUnknownKidJwkSource implements JWKSource<SecurityContext> {

  private static final ThreadFactory REFRESH_THREADS =
      Thread.ofVirtual().name("hookrelay-jwks-refresh").factory();

  private final JWKSetSource<SecurityContext> keys;
  private final long waitNanos;
  private final AtomicReference<FutureTask<JWKSet>> refresh = new AtomicReference<>();

  /**
   * @param keys the caching, rate-limited and outage-tolerant source {@code JWKSourceBuilder} built
   * @param unknownKidWait the longest a request waits for the refresh; zero never waits
   */
  BoundedUnknownKidJwkSource(JWKSetSource<SecurityContext> keys, Duration unknownKidWait) {
    this.keys = Objects.requireNonNull(keys, "keys");
    this.waitNanos = unknownKidWait.toNanos();
  }

  @Override
  public List<JWK> get(JWKSelector selector, SecurityContext context) throws KeySourceException {
    JWKSet cached =
        keys.getJWKSet(
            JWKSetCacheRefreshEvaluator.noRefresh(), System.currentTimeMillis(), context);
    List<JWK> matches = selector.select(cached);
    if (!matches.isEmpty()) {
      return matches;
    }
    return selector.select(awaitRefresh(cached, context));
  }

  private JWKSet awaitRefresh(JWKSet outdated, SecurityContext context) throws KeySourceException {
    FutureTask<JWKSet> running = refreshAfter(outdated, context);
    try {
      return running.get(waitNanos, TimeUnit.NANOSECONDS);
    } catch (TimeoutException stillRunning) {
      throw new JWKSetUnavailableException(
          "JWK set refresh still running after the unknown-kid wait", stillRunning);
    } catch (ExecutionException failed) {
      throw new KeySourceException("JWK set refresh failed", failed.getCause());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new JWKSetUnavailableException(
          "Interrupted waiting for the JWK set refresh", interrupted);
    }
  }

  /** The refresh in flight, or a new one for a set newer than {@code outdated}. */
  private FutureTask<JWKSet> refreshAfter(JWKSet outdated, SecurityContext context) {
    while (true) {
      FutureTask<JWKSet> current = refresh.get();
      if (current != null && !current.isDone()) {
        return current;
      }
      FutureTask<JWKSet> next =
          new FutureTask<>(() ->
              keys.getJWKSet(
                  JWKSetCacheRefreshEvaluator.referenceComparison(outdated),
                  System.currentTimeMillis(),
                  context));
      if (refresh.compareAndSet(current, next)) {
        start(next);
        return next;
      }
    }
  }

  /** Starts {@code task}; if no thread starts, cancels it so the next request starts another. */
  private static void start(FutureTask<JWKSet> task) {
    boolean started = false;
    try {
      REFRESH_THREADS.newThread(task).start();
      started = true;
    } finally {
      if (!started) {
        task.cancel(false);
      }
    }
  }
}
