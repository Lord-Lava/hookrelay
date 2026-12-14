/**
 * Tab from `<main>` while the page in it is still loading (docs/design/dashboard.md D.1 and G,
 * "Focus order"). The skip link moves focus to `<main>`, and the next Tab should reach the page's
 * first control. While the page is behind its loading skeleton (`loading.tsx`), `<main>` holds no
 * control but the footer's "Third-party notices", its last one, so that Tab went there. On a
 * document load this lasts at least 300 ms whenever the browser paints the shell before the page
 * arrives: React's streaming runtime reveals a Suspense boundary that completes after the first
 * paint no sooner than 300 ms after that paint, although its content has been received (Firefox
 * paints that early on some loads, the page arriving one console call after the shell).
 *
 * So a plain Tab on `<main>` itself, while a loading skeleton is in it and the browser's next stop
 * would leave the page's content (the footer, or nothing), waits for the page and then focuses its
 * first control, where the Tab would have gone; it also ends as soon as a control of the page comes
 * before the skeleton (a nested segment still loading below its parent's header). The wait is
 * bounded ({@link HOLD_LIMIT_MS}): when the page takes longer (a slow console call, a stalled
 * stream), the first control in `<main>` is focused then, which is where Chromium and Firefox would
 * have sent the Tab (the footer's link while the skeleton stays; with no stop in `<main>` at all,
 * focus would stay on it, which the shell's footer link rules out today). A second Tab
 * during the wait or Shift+Tab is the browser's own at once, and focus moved elsewhere meanwhile
 * stays where it is. With the page shown, or a control of the page before the skeleton, Tab is
 * always the browser's own. Before the shell hydrates nothing listens, so a Tab that early is the
 * browser's own too (a known limit, design D.1).
 *
 * The browser objects are parameters, so the unit tests drive them (test/pending-content.test.ts);
 * `PendingContentFocus` binds them.
 */

/** The attribute on the root of every `LoadingSkeleton`: while one is in `<main>`, its page is loading. */
export const LOADING_SKELETON_ATTRIBUTE = 'data-loading-skeleton';

/**
 * The attribute `PendingContentFocus` puts on `<main>` once its listener is bound (after the shell
 * hydrated); the e2e tests wait for it before their key sequences.
 */
export const BOUND_ATTRIBUTE = 'data-pending-content-focus';

/**
 * The longest a Tab waits for the page: React's reveal delay is at most 300 ms after the content
 * arrived, so a second is room for that and a little network, short of feeling like a lost key.
 */
export const HOLD_LIMIT_MS = 1_000;

/** The elements that can be Tab stops in the dashboard's pages, before their tab index and state are checked. */
const CONTROL_SELECTOR = 'a[href], area[href], button, input:not([type="hidden"]), select, textarea, summary, [tabindex]';

const RADIO_SELECTOR = 'input[type="radio"]';

/** The parts of a keydown event that decide whether it is a plain Tab. */
interface KeyEventLike extends Event {
  readonly key?: string;
  readonly shiftKey?: boolean;
  readonly altKey?: boolean;
  readonly ctrlKey?: boolean;
  readonly metaKey?: boolean;
}

export interface HoldTimers {
  readonly setTimeout: (callback: () => void, milliseconds: number) => unknown;
  readonly clearTimeout: (handle: unknown) => void;
}

export interface PendingContentTargets {
  /** `<main>`, whose keydown events are read while it holds focus. */
  readonly main: EventTarget;
  /** Whether `<main>` itself holds focus (not a control inside it). */
  readonly isFocused: () => boolean;
  /** Whether a loading skeleton is in `<main>`. */
  readonly isLoading: () => boolean;
  /** Whether the browser's next Tab stop from `<main>` would leave the page's content: the footer's link, or none. */
  readonly nextStopLeavesContent: () => boolean;
  /** Calls `callback` after each change of `<main>`'s content; returns the function that stops it. */
  readonly observe: (callback: () => void) => () => void;
  /** Focuses the first control in `<main>` that Tab would reach, if there is one. */
  readonly focusFirstControl: () => void;
  readonly timers: HoldTimers;
}

function isPlainTab(event: KeyEventLike): boolean {
  return event.key === 'Tab' && event.shiftKey !== true && event.altKey !== true && event.ctrlKey !== true && event.metaKey !== true;
}

/**
 * Holds a plain Tab pressed on `<main>` while its page is loading until the page is shown, or for
 * at most {@link HOLD_LIMIT_MS}, then focuses the first control in `<main>` if `<main>` still holds
 * focus. Returns the function that removes the listener and stops a wait.
 */
export function holdTabUntilContentShown(targets: PendingContentTargets): () => void {
  let holding: { readonly stopObserving: () => void; readonly timer: unknown } | null = null;
  const release = (): void => {
    if (holding !== null) {
      holding.stopObserving();
      targets.timers.clearTimeout(holding.timer);
      holding = null;
    }
  };
  const finish = (): void => {
    release();
    if (targets.isFocused()) {
      targets.focusFirstControl();
    }
  };
  const onKeyDown = (event: Event): void => {
    if ((event as KeyEventLike).key !== 'Tab') {
      return;
    }
    if (holding !== null || !isPlainTab(event)) {
      // A second Tab during the wait, or Shift+Tab: the browser's own move, now.
      release();
      return;
    }
    if (!targets.isFocused() || !targets.isLoading() || !targets.nextStopLeavesContent()) {
      return;
    }
    event.preventDefault();
    const stopObserving = targets.observe(() => {
      // The page is shown, or a control of it now comes before the skeleton that remains.
      if (!targets.isLoading() || !targets.nextStopLeavesContent()) {
        finish();
      }
    });
    // The page took too long: the first control in main (the footer's link while the skeleton stays), now.
    holding = { stopObserving, timer: targets.timers.setTimeout(finish, HOLD_LIMIT_MS) };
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
  /** A radio button's group and state (`input` elements only). */
  readonly name?: string;
  readonly checked?: boolean;
  matches(selector: string): boolean;
  closest(selector: string): unknown;
  /**
   * Missing before Safari 17.4; then a rendered element is one with a layout box, which also counts
   * a `visibility: hidden` element as a stop.
   */
  readonly checkVisibility?: (options?: { readonly visibilityProperty?: boolean }) => boolean;
  getClientRects(): { readonly length: number };
}

function isRendered(candidate: ControlCandidate): boolean {
  return typeof candidate.checkVisibility === 'function' ? candidate.checkVisibility({ visibilityProperty: true }) : candidate.getClientRects().length > 0;
}

function isTabStop(candidate: ControlCandidate): boolean {
  return candidate.tabIndex >= 0 && !candidate.matches(':disabled') && candidate.closest('[inert]') === null && isRendered(candidate);
}

/**
 * The first element in `root`, in document order, that Tab stops on: a link, button, field,
 * summary or explicit tab stop with a tab index of 0 or more, enabled, not inert and rendered. A
 * radio group (radio buttons of one name in `root`) is one stop, on its checked button, or its first
 * when none is checked: close to the browsers' Tab order, not the same in every case (they group by
 * form owner and treat a disabled checked button differently); the dashboard's one radio group is
 * the account page's theme choice, whose buttons share one form and are never disabled. Safari's
 * default Tab order also skips links, which this does not model.
 */
export function firstControl<T extends ControlCandidate>(root: { querySelectorAll(selector: string): Iterable<T> }): T | null {
  const stops = [...root.querySelectorAll(CONTROL_SELECTOR)].filter(isTabStop);
  const first = stops[0];
  if (first === undefined) {
    return null;
  }
  if (first.matches(RADIO_SELECTOR) && first.name !== undefined && first.name !== '') {
    return stops.find((stop) => stop.matches(RADIO_SELECTOR) && stop.name === first.name && stop.checked === true) ?? first;
  }
  return first;
}
