'use client';

import { useEffect, useRef } from 'react';

/**
 * Escape and a click outside close a `<details>` disclosure and return focus to its summary
 * (sections D.3 and D.4). Without JavaScript the disclosure still opens and closes natively.
 */
export function useDisclosure() {
  const ref = useRef<HTMLDetailsElement>(null);
  useEffect(() => {
    const details = ref.current;
    if (details === null) {
      return;
    }
    const close = (restoreFocus: boolean): void => {
      if (details.open) {
        details.open = false;
        if (restoreFocus) {
          details.querySelector('summary')?.focus();
        }
      }
    };
    const onKeyDown = (event: KeyboardEvent): void => {
      if (event.key === 'Escape' && details.open) {
        event.stopPropagation();
        close(true);
      }
    };
    const onPointerDown = (event: PointerEvent): void => {
      if (event.target instanceof Node && !details.contains(event.target)) {
        close(false);
      }
    };
    details.addEventListener('keydown', onKeyDown);
    document.addEventListener('pointerdown', onPointerDown);
    return () => {
      details.removeEventListener('keydown', onKeyDown);
      document.removeEventListener('pointerdown', onPointerDown);
    };
  }, []);
  return ref;
}
