'use client';

import { useEffect } from 'react';

import { firstControl, holdTabUntilContentShown, LOADING_SKELETON_ATTRIBUTE } from './pending-content.ts';

/**
 * Binds `holdTabUntilContentShown` to the shell's `<main>` (docs/design/dashboard.md D.1): a Tab
 * from `<main>` while its page is still behind the loading skeleton reaches the page's first
 * control once the page is shown, instead of the footer after the skeleton. Renders nothing.
 */
export function PendingContentFocus() {
  useEffect(() => {
    const main = document.getElementById('main');
    if (main === null) {
      return undefined;
    }
    return holdTabUntilContentShown({
      main,
      isFocused: () => document.activeElement === main,
      isLoading: () => main.querySelector(`[${LOADING_SKELETON_ATTRIBUTE}]`) !== null,
      observe: (callback) => {
        const observer = new MutationObserver(callback);
        observer.observe(main, { childList: true, subtree: true });
        return () => observer.disconnect();
      },
      focusFirstControl: () => firstControl({ querySelectorAll: (selector) => main.querySelectorAll<HTMLElement>(selector) })?.focus(),
    });
  }, []);
  return null;
}
