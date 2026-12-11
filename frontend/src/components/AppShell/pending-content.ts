/**
 * Tab from `<main>` while the page in it is still loading (docs/design/dashboard.md D.1 and G,
 * "Focus order"). The skip link moves focus to `<main>`, and the next Tab should reach the page's
 * first control. While the page is behind its loading skeleton (`loading.tsx`), `<main>` holds no
 * control but the footer's "Third-party notices", its last one, so that Tab went there. On a
 * document load this lasts at least 300 ms whenever the browser paints the shell before the page
 * arrives: React's streaming runtime reveals a Suspense boundary that completes after the first
 * paint no sooner than 300 ms after that paint, although its content has been received (Firefox
 * paints that early on some loads, the page arriving one console call after the shell). So a plain
 * Tab on `<main>` itself while a loading skeleton is in it waits for the page and then focuses its
 * first control, where the Tab would have gone; a second Tab during the wait or Shift+Tab is the
 * browser's own at once, and focus moved elsewhere meanwhile stays where it is. With the page
 * shown, Tab is always the browser's own.
 *
 * The browser objects are parameters, so the unit tests drive them (test/pending-content.test.ts);
 * `PendingContentFocus` binds them.
 */

/** The attribute on the root of every `LoadingSkeleton`: while one is in `<main>`, its page is loading. */
export const LOADING_SKELETON_ATTRIBUTE = 'data-loading-skeleton';

/** The elements that can be Tab stops in the dashboard's pages, before their tab index and state are checked. */
const CONTROL_SELECTOR = 'a[href], area[href], button, input:not([type="hidden"]), select, textarea, summary, [tabindex]';

/** The parts of a keydown event that decide whether it is a plain Tab. */
interface KeyEventLike extends Event {
  readonly key?: string;
  readonly shiftKey?: boolean;
  readonly altKey?: boolean;
  readonly ctrlKey?: boolean;
  readonly metaKey?: boolean;
}

export interface PendingContentTargets {
  /** `<main>`, whose keydown events are read while it holds focus. */
  readonly main: EventTarget;
  /** Whether `<main>` itself holds focus (not a control inside it). */
  readonly isFocused: () => boolean;
  /** Whether a loading skeleton is in `<main>`. */
  readonly isLoading: () => boolean;
  /** Calls `callback` after each change of `<main>`'s content; returns the function that stops it. */
  readonly observe: (callback: () => void) => () => void;
  /** Focuses the first control in `<main>` that Tab would reach, if there is one. */
  readonly focusFirstControl: () => void;
}

function isPlainTab(event: KeyEventLike): boolean {
  return event.key === 'Tab' && event.shiftKey !== true && event.altKey !== true && event.ctrlKey !== true && event.metaKey !== true;
}

/**
 * Holds a plain Tab pressed on `<main>` while its page is loading until the page is shown, then
 * focuses the page's first control if `<main>` still holds focus. Returns the function that removes
 * the listener and stops a wait.
 */
export function holdTabUntilContentShown(targets: PendingContentTargets): () => void {
  let stopWaiting: (() => void) | null = null;
  const release = (): void => {
    stopWaiting?.();
    stopWaiting = null;
  };
  const onKeyDown = (event: Event): void => {
    if ((event as KeyEventLike).key !== 'Tab') {
      return;
    }
    if (stopWaiting !== null || !isPlainTab(event)) {
      // A second Tab during the wait, or Shift+Tab: the browser's own move, now.
      release();
      return;
    }
    if (!targets.isFocused() || !targets.isLoading()) {
      return;
    }
    event.preventDefault();
    stopWaiting = targets.observe(() => {
      if (targets.isLoading()) {
        return;
      }
      release();
      if (targets.isFocused()) {
        targets.focusFirstControl();
      }
    });
  };
  targets.main.addEventListener('keydown', onKeyDown);
  return () => {
    release();
    targets.main.removeEventListener('keydown', onKeyDown);
  };
}

/** The parts of an element that decide whether Tab stops on it. */
export interface ControlCandidate {
  readonly tabIndex: number;
  matches(selector: string): boolean;
  closest(selector: string): unknown;
  checkVisibility(options?: { readonly visibilityProperty?: boolean }): boolean;
}

/**
 * The first element in `root`, in document order, that Tab stops on: a link, button, field,
 * summary or explicit tab stop with a tab index of 0 or more, enabled, not inert and rendered.
 */
export function firstControl<T extends ControlCandidate>(root: { querySelectorAll(selector: string): Iterable<T> }): T | null {
  for (const candidate of root.querySelectorAll(CONTROL_SELECTOR)) {
    if (candidate.tabIndex >= 0 && !candidate.matches(':disabled') && candidate.closest('[inert]') === null && candidate.checkVisibility({ visibilityProperty: true })) {
      return candidate;
    }
  }
  return null;
}
