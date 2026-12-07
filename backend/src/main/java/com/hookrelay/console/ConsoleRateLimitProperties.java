package com.hookrelay.console;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Console rate limits ({@code hookrelay.console.rate-limit.*}, {@code docs/AUTH_PLAN.md} step A.8,
 * G and Section 8; ADR-030 amendment), bound as {@link ConsoleProperties#rateLimit()}: the per-user
 * request window of {@code ConsoleRateLimiter} and the per-action quotas of {@code
 * ConsoleActionLimiter}, both counted in PostgreSQL across instances. A null value takes the plan's
 * default (approved 2026-12-05, question Q-A10). An unknown action key, a non-positive value or a
 * value out of range fails start-up; the messages name properties, never values.
 *
 * @param requests console requests one user may make per window (default 600), 1 to {@value
 *     #MAX_REQUESTS}
 * @param windowSeconds the length of the request window in seconds (default 60), 1 to {@value
 *     #MAX_WINDOW_SECONDS}
 * @param actions every {@link ConsoleAction}'s quota by {@link ConsoleAction#key()}: the bound
 *     overrides (keys under {@code actions}, each with an optional {@code limit} and {@code
 *     window}) completed with the defaults; never null, holds every action
 */
public record ConsoleRateLimitProperties(
    Integer requests, Integer windowSeconds, Map<String, ActionQuota> actions) {

  /** Largest {@code requests}. */
  public static final int MAX_REQUESTS = 100_000;

  /** Largest {@code window-seconds}. */
  public static final int MAX_WINDOW_SECONDS = 3_600;

  /** Largest action {@code limit}. */
  public static final int MAX_ACTION_LIMIT = 1_000_000;

  /** Longest action {@code window}. */
  public static final Duration MAX_ACTION_WINDOW = Duration.ofDays(31);

  private static final String PREFIX = "hookrelay.console.rate-limit.";

  public ConsoleRateLimitProperties {
    requests = requests == null ? 600 : requests;
    windowSeconds = windowSeconds == null ? 60 : windowSeconds;
    if (requests < 1 || requests > MAX_REQUESTS) {
      throw new IllegalArgumentException(PREFIX + "requests must be from 1 to " + MAX_REQUESTS);
    }
    if (windowSeconds < 1 || windowSeconds > MAX_WINDOW_SECONDS) {
      throw new IllegalArgumentException(
          PREFIX + "window-seconds must be from 1 to " + MAX_WINDOW_SECONDS);
    }
    actions = completed(actions == null ? Map.of() : actions);
  }

  /** The defaults of every limit. */
  public static ConsoleRateLimitProperties defaults() {
    return new ConsoleRateLimitProperties(null, null, null);
  }

  /** The quota of {@code action}: its limit and window. */
  public ActionQuota quota(ConsoleAction action) {
    return actions.get(action.key());
  }

  /**
   * One action's quota ({@code hookrelay.console.rate-limit.actions.<key>.*}).
   *
   * @param limit actions allowed per window, 1 to {@value #MAX_ACTION_LIMIT}; null takes the
   *     action's default
   * @param window the window, whole seconds from {@code 1s} to {@code 31d}; null takes the action's
   *     default
   */
  public record ActionQuota(Integer limit, Duration window) {

    /** The window in seconds, the unit {@code console_action_limits} is charged in. */
    public long windowSeconds() {
      return window.toSeconds();
    }
  }

  /** Every action's quota, by key: the overrides validated and completed with the defaults. */
  private static Map<String, ActionQuota> completed(Map<String, ActionQuota> overrides) {
    for (String key : overrides.keySet()) {
      if (ConsoleAction.ofKey(key).isEmpty()) {
        throw new IllegalArgumentException(
            PREFIX
                + "actions."
                + key
                + " is not a console action; the actions are "
                + Arrays.stream(ConsoleAction.values())
                    .map(ConsoleAction::key)
                    .collect(Collectors.joining(", ")));
      }
    }
    Map<String, ActionQuota> quotas = new LinkedHashMap<>();
    for (ConsoleAction action : ConsoleAction.values()) {
      ActionQuota override = overrides.get(action.key());
      Integer limit = override == null ? null : override.limit();
      Duration window = override == null ? null : override.window();
      quotas.put(
          action.key(),
          validated(
              action,
              limit == null ? action.defaultLimit() : limit,
              window == null ? action.defaultWindow() : window));
    }
    return Map.copyOf(quotas);
  }

  private static ActionQuota validated(ConsoleAction action, int limit, Duration window) {
    String name = PREFIX + "actions." + action.key() + ".";
    if (limit < 1 || limit > MAX_ACTION_LIMIT) {
      throw new IllegalArgumentException(name + "limit must be from 1 to " + MAX_ACTION_LIMIT);
    }
    if (window.isNegative()
        || window.isZero()
        || window.getNano() != 0
        || window.compareTo(MAX_ACTION_WINDOW) > 0) {
      throw new IllegalArgumentException(
          name + "window must be whole seconds from 1s to " + MAX_ACTION_WINDOW.toDays() + "d");
    }
    return new ActionQuota(limit, window);
  }
}
