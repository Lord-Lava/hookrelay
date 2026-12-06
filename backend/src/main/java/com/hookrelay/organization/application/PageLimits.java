package com.hookrelay.organization.application;

import com.hookrelay.common.InvalidRequestException;

/** Page sizes of the console's lists ({@code docs/AUTH_PLAN.md} step A.3, F). */
public final class PageLimits {

  /** Largest page. */
  public static final int MAX_LIMIT = 100;

  /** The page size when the request names none. */
  public static final int DEFAULT_LIMIT = 50;

  /** The fixed detail of a refused {@code limit}. */
  public static final String LIMIT_DETAIL = "limit must be between 1 and " + MAX_LIMIT;

  private PageLimits() {}

  /**
   * The requested page size, or {@link #DEFAULT_LIMIT} when absent.
   *
   * @throws InvalidRequestException when it is outside 1 to {@value #MAX_LIMIT}
   */
  public static int limit(Integer limit) {
    if (limit == null) {
      return DEFAULT_LIMIT;
    }
    if (limit < 1 || limit > MAX_LIMIT) {
      throw new InvalidRequestException(LIMIT_DETAIL);
    }
    return limit;
  }
}
