package com.hookrelay.auth.console;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.hookrelay.testsupport.concurrency.Races;
import com.hookrelay.testsupport.time.Poll;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSetUnavailableException;
import com.nimbusds.jose.jwk.source.RateLimitReachedException;
import com.nimbusds.jose.proc.SecurityContext;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/**
 * The bounded unknown-{@code kid} wait of the console's key source ({@link
 * BoundedUnknownKidJwkSource}, finding R9.1-D3), against a scripted {@link JWKSetSource} that
 * stands in for Nimbus's caching chain: it serves the cached set to a {@code noRefresh} call, and
 * holds a refresh until the test releases it. Over HTTP with the real chain: {@code
 * ConsoleJwksSlowEndpointHttpIntegrationTest} and {@code
 * ConsoleJwksKeyRotationHttpIntegrationTest}.
 */
class BoundedUnknownKidJwkSourceTest {

  private static final Duration WAIT = Duration.ofMillis(100);
  private static final Duration WELL_ABOVE_WAIT = Duration.ofSeconds(1);

  private JWK current;
  private JWK rotated;
  private ScriptedKeys keys;
  private final AtomicInteger expiries = new AtomicInteger();

  @BeforeEach
  void keys() throws JOSEException {
    current = new OctetSequenceKeyGenerator(256).keyID("current").generate();
    rotated = new OctetSequenceKeyGenerator(256).keyID("rotated").generate();
    keys = new ScriptedKeys(new JWKSet(current), new JWKSet(List.of(current, rotated)));
  }

  @AfterEach
  void releaseRefreshes() {
    keys.release();
  }

  // ==================== CACHED KEY TESTS ====================

  @Test
  void givenKidInCachedSet_whenGet_thenCachedKeyWithoutRefresh() throws Exception {
    // Given
    keys.hold();
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, WAIT, expiries::incrementAndGet);

    // When
    List<JWK> found = source.get(selector("current"), null);

    // Then
    assertThat(found).containsExactly(current);
    assertThat(keys.refreshes()).isZero();
  }

  // ==================== UNKNOWN KID TESTS ====================

  @Test
  void givenSlowRefresh_whenUnknownKid_thenUnavailableAfterTheWaitAndRefreshOffRequestThread() {
    // Given: the refresh does not answer
    keys.hold();
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, WAIT, expiries::incrementAndGet);

    // When
    long started = System.nanoTime();
    assertThatThrownBy(() -> source.get(selector("rotated"), null))
        .isInstanceOf(JWKSetUnavailableException.class);
    Duration elapsed = Duration.ofNanos(System.nanoTime() - started);

    // Then: the request waited the bound, not the refresh; the refresh runs on its own virtual
    // thread and is still running
    assertThat(elapsed).isGreaterThanOrEqualTo(WAIT).isLessThan(WELL_ABOVE_WAIT);
    Poll.until(
        Duration.ofSeconds(5),
        "the refresh reaching the source",
        () -> keys.refreshThread() != null);
    assertThat(keys.refreshes()).isEqualTo(1);
    assertThat(keys.refreshThread().getName()).isEqualTo("hookrelay-jwks-refresh");
    assertThat(keys.refreshThread().isVirtual()).isTrue();
    assertThat(keys.refreshThread().isAlive()).isTrue();
    assertThat(expiries).hasValue(1);
  }

  @Test
  void givenZeroWait_whenUnknownKidAndSlowRefresh_thenUnavailableWithoutWaiting() {
    // Given
    keys.hold();
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, Duration.ZERO, expiries::incrementAndGet);

    // When
    long started = System.nanoTime();
    assertThatThrownBy(() -> source.get(selector("rotated"), null))
        .isInstanceOf(JWKSetUnavailableException.class);

    // Then: refused at once; the refresh still started
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(WELL_ABOVE_WAIT);
    Poll.until(
        Duration.ofSeconds(5), "the refresh reaching the source", () -> keys.refreshes() == 1);
  }

  @Test
  void givenRefreshInFlight_whenConcurrentUnknownKidRequests_thenAllShareOneRefresh()
      throws Exception {
    // Given
    keys.hold();
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, WAIT, expiries::incrementAndGet);

    // When: 16 requests at once, each with a key ID the cached set lacks
    List<String> outcomes =
        Races.race(
            16,
            () -> {
              try {
                return "found " + source.get(selector("rotated"), null).size();
              } catch (KeySourceException refused) {
                return refused.getClass().getSimpleName();
              }
            });

    // Then: each was refused after the wait, and only one refresh reached the source
    assertThat(outcomes).hasSize(16).containsOnly("JWKSetUnavailableException");
    assertThat(keys.refreshes()).isEqualTo(1);
    assertThat(expiries).hasValue(16);
  }

  @Test
  void givenRefreshAnswersWithinWait_whenRotatedKid_thenRotatedKeyOnTheFirstRequest()
      throws Exception {
    // Given: a prompt refresh, a generous wait
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, Duration.ofSeconds(10), expiries::incrementAndGet);

    // When
    List<JWK> found = source.get(selector("rotated"), null);

    // Then
    assertThat(found).containsExactly(rotated);
    assertThat(keys.refreshes()).isEqualTo(1);
    assertThat(expiries).hasValue(0);
  }

  @Test
  void givenRefreshCompletedAfterTheWait_whenRetried_thenRotatedKeyWithoutAnotherRefresh()
      throws Exception {
    // Given: the first request gave up waiting for a held refresh
    keys.hold();
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, WAIT, expiries::incrementAndGet);
    assertThatThrownBy(() -> source.get(selector("rotated"), null))
        .isInstanceOf(JWKSetUnavailableException.class);

    // When: the refresh completes, then the client retries
    keys.release();
    Poll.until(Duration.ofSeconds(5), "the refresh cached the new set", keys::refreshed);
    List<JWK> retried = source.get(selector("rotated"), null);

    // Then: the retry finds the key in the cached set
    assertThat(retried).containsExactly(rotated);
    assertThat(keys.refreshes()).isEqualTo(1);
  }

  @Test
  void givenRefreshStillMissingTheKid_whenUnknownKid_thenNoKeyAndNoError() throws Exception {
    // Given
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, Duration.ofSeconds(10), expiries::incrementAndGet);

    // When
    List<JWK> found = source.get(selector("never-published"), null);

    // Then: Nimbus refuses the token for want of a key
    assertThat(found).isEmpty();
    assertThat(keys.refreshes()).isEqualTo(1);
  }

  // ==================== ERROR HANDLING TESTS ====================

  @Test
  void givenRefreshFails_whenUnknownKid_thenKeySourceExceptionAndNextRequestRefreshesAgain()
      throws Exception {
    // Given: the rate-limited source refuses the first refresh
    keys.failNextRefresh(new RateLimitReachedException());
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, Duration.ofSeconds(10), expiries::incrementAndGet);

    // When
    assertThatThrownBy(() -> source.get(selector("rotated"), null))
        .isInstanceOf(KeySourceException.class)
        .hasCauseInstanceOf(RateLimitReachedException.class);
    List<JWK> next = source.get(selector("rotated"), null);

    // Then: a failed refresh is not reused; the next request starts its own
    assertThat(next).containsExactly(rotated);
    assertThat(keys.refreshes()).isEqualTo(2);
  }

  @Test
  void givenRefreshThrowsError_whenUnknownKid_thenErrorRethrownNotMappedToKeySourceException() {
    // Given: the refresh fails with an Error, not an exception of the key source
    StackOverflowError fatal = new StackOverflowError("scripted");
    keys.failNextRefreshWith(fatal);
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, Duration.ofSeconds(10), expiries::incrementAndGet);

    // When / Then: the Error propagates as itself, so it is never answered as an ordinary 401
    assertThatThrownBy(() -> source.get(selector("rotated"), null)).isSameAs(fatal);
    assertThat(expiries).hasValue(0);
  }

  @Test
  void givenRequestMdc_whenRefreshRuns_thenRefreshThreadCarriesCopyAndRequestMdcUnchanged()
      throws Exception {
    // Given: the request thread's correlation identifier
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, Duration.ofSeconds(10), expiries::incrementAndGet);
    MDC.put("requestId", "req-r91-d3");
    try {
      // When
      source.get(selector("rotated"), null);

      // Then: the refresh logged under the same requestId; the request's MDC is untouched
      assertThat(keys.refreshRequestId()).isEqualTo("req-r91-d3");
      assertThat(MDC.get("requestId")).isEqualTo("req-r91-d3");
    } finally {
      MDC.remove("requestId");
    }
  }

  @Test
  void givenInterruptedRequestThread_whenWaitingForRefresh_thenUnavailableAndInterruptKept() {
    // Given
    keys.hold();
    BoundedUnknownKidJwkSource source =
        new BoundedUnknownKidJwkSource(keys, WELL_ABOVE_WAIT, expiries::incrementAndGet);

    // When
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> source.get(selector("rotated"), null))
          .isInstanceOf(JWKSetUnavailableException.class)
          .hasCauseInstanceOf(InterruptedException.class);

      // Then
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  // ==================== HELPERS ====================

  private static JWKSelector selector(String keyId) {
    return new JWKSelector(new JWKMatcher.Builder().keyID(keyId).build());
  }

  /**
   * Nimbus's caching chain as {@link BoundedUnknownKidJwkSource} sees it: a {@code noRefresh} call
   * returns the cached set; any other call is a refresh, which can be held, fails once if told to,
   * and otherwise caches and returns the refreshed set.
   */
  private static final class ScriptedKeys implements JWKSetSource<SecurityContext> {

    private final JWKSet refreshedSet;
    private final AtomicReference<JWKSet> cached;
    private final AtomicInteger refreshes = new AtomicInteger();
    private final AtomicReference<Thread> refreshThread = new AtomicReference<>();
    private final AtomicReference<KeySourceException> nextFailure = new AtomicReference<>();
    private final AtomicReference<Error> nextError = new AtomicReference<>();
    private final AtomicReference<String> refreshRequestId = new AtomicReference<>();
    private volatile CountDownLatch gate = new CountDownLatch(0);

    ScriptedKeys(JWKSet initial, JWKSet refreshedSet) {
      this.cached = new AtomicReference<>(initial);
      this.refreshedSet = refreshedSet;
    }

    void hold() {
      gate = new CountDownLatch(1);
    }

    void release() {
      gate.countDown();
    }

    void failNextRefresh(KeySourceException failure) {
      nextFailure.set(failure);
    }

    void failNextRefreshWith(Error error) {
      nextError.set(error);
    }

    String refreshRequestId() {
      return refreshRequestId.get();
    }

    int refreshes() {
      return refreshes.get();
    }

    Thread refreshThread() {
      return refreshThread.get();
    }

    boolean refreshed() {
      return cached.get() == refreshedSet;
    }

    @Override
    public JWKSet getJWKSet(
        JWKSetCacheRefreshEvaluator refreshEvaluator, long currentTime, SecurityContext context)
        throws KeySourceException {
      JWKSet now = cached.get();
      if (!refreshEvaluator.requiresRefresh(now)) {
        return now;
      }
      refreshes.incrementAndGet();
      refreshThread.set(Thread.currentThread());
      refreshRequestId.set(MDC.get("requestId"));
      try {
        if (!gate.await(30, TimeUnit.SECONDS)) {
          throw new JWKSetUnavailableException("held refresh never released");
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new JWKSetUnavailableException("interrupted", interrupted);
      }
      Error error = nextError.getAndSet(null);
      if (error != null) {
        throw error;
      }
      KeySourceException failure = nextFailure.getAndSet(null);
      if (failure != null) {
        throw failure;
      }
      cached.set(refreshedSet);
      return refreshedSet;
    }

    @Override
    public void close() {
      release();
    }
  }
}
