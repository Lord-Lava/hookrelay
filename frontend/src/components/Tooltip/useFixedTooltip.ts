'use client';

import { useLayoutEffect } from 'react';
import type { RefObject } from 'react';

import { keepTooltipPlaced } from './placement.ts';

/**
 * While `shown`, keeps the tooltip of `ref` placed with fixed coordinates inside the viewport, next
 * to its anchor, and marks it `data-placed` once placed (`placement.ts`): again on every scroll, in
 * any scroll container, on resize, and when the stylesheet shows it again after hiding it while
 * `shown` stayed true. Shared by `RelativeTime` and `TruncatedText`.
 */
export function useFixedTooltip(ref: RefObject<HTMLElement | null>, shown: boolean): void {
  useLayoutEffect(() => {
    const element = ref.current;
    if (!shown || element === null) {
      return undefined;
    }
    return keepTooltipPlaced<HTMLElement>(element, { window, ResizeObserver });
  }, [ref, shown]);
}
