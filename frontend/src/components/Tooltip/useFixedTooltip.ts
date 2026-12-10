'use client';

import { useLayoutEffect } from 'react';
import type { RefObject } from 'react';

/** The tooltip's distance from the viewport's edges and from its anchor, in CSS px. */
const EDGE_PX = 8;
const GAP_PX = 4;

/**
 * Places a shown tooltip next to its anchor (its parent element) with fixed coordinates kept inside
 * the viewport: above the anchor, or below it when there is no room above. A table region that
 * scrolls sideways clips everything in it on both axes, so an absolutely positioned tooltip there
 * was cut off (F.9 accessibility review A7, PR review 5). Set through the CSSOM, which the
 * style-src policy does not govern (design H.2); `data-below` tells the stylesheet on which side to
 * put the pointer bridge.
 */
export function placeTooltip(tooltip: HTMLElement): void {
  const anchor = tooltip.parentElement?.getBoundingClientRect();
  if (anchor === undefined) {
    return;
  }
  const box = tooltip.getBoundingClientRect();
  const left = Math.min(Math.max(anchor.left, EDGE_PX), Math.max(EDGE_PX, window.innerWidth - EDGE_PX - box.width));
  const above = anchor.top - GAP_PX - box.height;
  const below = above < EDGE_PX && anchor.bottom + GAP_PX + box.height <= window.innerHeight - EDGE_PX;
  const top = below ? anchor.bottom + GAP_PX : Math.max(EDGE_PX, above);
  tooltip.style.setProperty('left', `${Math.round(left)}px`);
  tooltip.style.setProperty('top', `${Math.round(top)}px`);
  tooltip.toggleAttribute('data-below', below);
}

/**
 * While `shown`, keeps the tooltip of `ref` placed (again on every scroll, in any scroll container,
 * and on resize) and marks it `data-placed`; the stylesheets keep a tooltip invisible until then,
 * since before this effect it would show at the viewport's corner. Shared by `RelativeTime` and
 * `TruncatedText`.
 */
export function useFixedTooltip(ref: RefObject<HTMLElement | null>, shown: boolean): void {
  useLayoutEffect(() => {
    const element = ref.current;
    if (!shown || element === null) {
      return undefined;
    }
    const place = (): void => placeTooltip(element);
    place();
    element.dataset['placed'] = '';
    window.addEventListener('scroll', place, true);
    window.addEventListener('resize', place);
    return () => {
      delete element.dataset['placed'];
      window.removeEventListener('scroll', place, true);
      window.removeEventListener('resize', place);
    };
  }, [ref, shown]);
}
