package com.hookrelay.organization.application;

import java.util.List;

/**
 * One keyset page of a console list ({@code KeysetCursor}).
 *
 * @param items the page's items, at most the requested limit
 * @param nextCursor the opaque cursor of the next page, or null on the last page
 */
public record Page<T>(List<T> items, String nextCursor) {

  public Page {
    items = List.copyOf(items);
  }
}
