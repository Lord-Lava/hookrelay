'use client';

import { useEffect } from 'react';

import { BOUND_ATTRIBUTE, firstControl, holdTabUntilContentShown, LOADING_SKELETON_ATTRIBUTE } from './pending-content.ts';

/**
 * The shell's footer (`SiteFooter`, the last child of `<main>`) and what a layout renders after its
 * page (`data-after-page-content`, the account page's theme choice): a Tab stop there has left the
 * page's content.
 */
const FOOTER_SELECTOR = '#main > footer, #main [data-after-page-content]';

/**
 * Binds `holdTabUntilContentShown` to the shell's `<main>` (docs/design/dashboard.md D.1): a Tab
 * from `<main>` while its page is still behind the loading skeleton reaches the page's first
 * control once the page is shown, instead of the footer after the skeleton. Marks `<main>` with
 * `data-pending-content-focus` once bound. Renders nothing.
 */
export function PendingContentFocus() {
  useEffect(() => {
    const main = document.getElementById('main');
    if (main === null) {
      return undefined;
    }
    const first = (): HTMLElement | null => firstControl({ querySelectorAll: (selector) => main.querySelectorAll<HTMLElement>(selector) });
    const unbind = holdTabUntilContentShown({
      main,
      isFocused: () => document.activeElement === main,
      isLoading: () => main.querySelector(`[${LOADING_SKELETON_ATTRIBUTE}]`) !== null,
      nextStopLeavesContent: () => {
        const stop = first();
        return stop === null || stop.closest(FOOTER_SELECTOR) !== null;
      },
      observe: (callback) => {
        const observer = new MutationObserver(callback);
        observer.observe(main, { childList: true, subtree: true });
        return () => observer.disconnect();
      },
      focusFirstControl: () => first()?.focus(),
      timers: {
        setTimeout: (callback, milliseconds) => window.setTimeout(callback, milliseconds),
        clearTimeout: (handle) => window.clearTimeout(handle as number),
      },
    });
    main.setAttribute(BOUND_ATTRIBUTE, 'bound');
    return () => {
      main.removeAttribute(BOUND_ATTRIBUTE);
      unbind();
    };
  }, []);
  return null;
}
