package com.hookrelay.common.pagination;

import java.util.List;

/**
 * One keyset page of a console list ({@link KeysetCursor}; {@code docs/AUTH_PLAN.md} steps A.3 to
 * A.5): the organization's members, audit events and invitations, and a project's API keys.
 *
 * @param items the page's items, at most the requested limit
 * @param nextCursor the opaque cursor of the next page, or null on the last page
 */
public record Page<T>(List<T> items, String nextCursor) {

  public Page {
    items = List.copyOf(items);
  }
}
