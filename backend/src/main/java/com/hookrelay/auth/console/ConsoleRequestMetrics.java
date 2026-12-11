package com.hookrelay.auth.console;

import com.hookrelay.common.metrics.HookRelayMeters;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * The console's meters (step A.2 of {@code docs/AUTH_PLAN.md}, H.7; {@code docs/observability.md}):
 * {@code hookrelay.console.requests{outcome}}, {@code hookrelay.console.jwks_fetch_failures} and
 * {@code hookrelay.console.jwks_unknown_kid_wait_expiries}. Tags are bounded: no user, organization
 * or path.
 *
 * <p>The outcomes are decisions, not requests: {@code authenticated}, {@code unauthenticated} and
 * {@code email_unverified} are the user checks (step A.2); {@code forbidden} and {@code not_found}
 * (step A.3) are the permission interceptor's decisions on a request that was {@code authenticated}
 * first, so such a request counts under both. {@code rate_limited} (step A.8) is a 429: a request
 * beyond its user's request window, counted instead of {@code authenticated} because the user check
 * stops there, or a limited action beyond its quota, counted after {@code authenticated}.
 */
public class ConsoleRequestMetrics {

  private final Counter authenticated;
  private final Counter unauthenticated;
  private final Counter emailUnverified;
  private final Counter forbidden;
  private final Counter notFound;
  private final Counter rateLimited;
  private final Counter jwksFetchFailures;
  private final Counter jwksUnknownKidWaitExpiries;

  public ConsoleRequestMetrics(MeterRegistry registry) {
    authenticated = outcome(registry, "authenticated");
    unauthenticated = outcome(registry, "unauthenticated");
    emailUnverified = outcome(registry, "email_unverified");
    forbidden = outcome(registry, "forbidden");
    notFound = outcome(registry, "not_found");
    rateLimited = outcome(registry, "rate_limited");
    jwksFetchFailures =
        Counter.builder(HookRelayMeters.CONSOLE_JWKS_FETCH_FAILURES)
            .description("JWKS retrievals from the identity provider that failed")
            .register(registry);
    jwksUnknownKidWaitExpiries =
        Counter.builder(HookRelayMeters.CONSOLE_JWKS_UNKNOWN_KID_WAIT_EXPIRIES)
            .description(
                "Unknown-kid console requests refused because the key refetch was too slow")
            .register(registry);
  }

  private static Counter outcome(MeterRegistry registry, String outcome) {
    return Counter.builder(HookRelayMeters.CONSOLE_REQUESTS)
        .description("Console request authentication and authorization decisions, by outcome")
        .tag(HookRelayMeters.OUTCOME, outcome)
        .register(registry);
  }

  /** Every console check passed. */
  public void authenticated() {
    authenticated.increment();
  }

  /** 401: no, a rejected or an unusable token, or an inactive user. */
  public void unauthenticated() {
    unauthenticated.increment();
  }

  /** 403: the route requires a verified email address. */
  public void emailUnverified() {
    emailUnverified.increment();
  }

  /** 403: the member's role lacks the route's permission (step A.3). */
  public void forbidden() {
    forbidden.increment();
  }

  /**
   * 404: the route's organization or project selector matched no membership of the user (step A.3).
   */
  public void notFound() {
    notFound.increment();
  }

  /** 429: the user's request window, or an action's quota, is used (step A.8). */
  public void rateLimited() {
    rateLimited.increment();
  }

  /** A JWKS request failed (connection, timeout, non-2xx status, oversized body). */
  public void jwksFetchFailed() {
    jwksFetchFailures.increment();
  }

  /**
   * An unknown-{@code kid} request's wait for the key set refetch expired; it was refused while the
   * refetch carried on (finding R9.1-D3).
   */
  public void jwksUnknownKidWaitExpired() {
    jwksUnknownKidWaitExpiries.increment();
  }
}
