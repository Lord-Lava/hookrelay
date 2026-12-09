/**
 * The sidebar's current item (docs/design/dashboard.md D.2). Pure, so the unit tests check it.
 */

export interface CurrentnessRule {
  readonly href: string;
  /** Current only on exactly this path (the overview), else on the path and below it. */
  readonly exact?: boolean;
  /**
   * Other path prefixes the item stands for: an event's page is reached from a delivery, so the
   * project's Deliveries item is current there (F.6 UI review U10).
   */
  readonly alsoCurrentBelow?: readonly string[];
}

const isAtOrBelow = (pathname: string, prefix: string): boolean => pathname === prefix || pathname.startsWith(`${prefix}/`);

/** Whether the sidebar marks `item` as the current page (`aria-current="page"`) at `pathname`. */
export function isCurrentItem(pathname: string, item: CurrentnessRule): boolean {
  if (item.exact === true) {
    return pathname === item.href;
  }
  return isAtOrBelow(pathname, item.href) || (item.alsoCurrentBelow ?? []).some((prefix) => isAtOrBelow(pathname, prefix));
}
