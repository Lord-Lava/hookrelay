import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

import { BOUND_ATTRIBUTE, firstControl, HOLD_LIMIT_MS, holdTabUntilContentShown, LOADING_SKELETON_ATTRIBUTE } from '#components/AppShell/pending-content.ts';
import type { ControlCandidate, PendingContentTargets } from '#components/AppShell/pending-content.ts';

// A Tab from the shell's <main> while its page is behind the loading skeleton (design D.1 and G,
// "Focus order"; the maintainer's Firefox run of 2026-12-11: skip link, Enter, Tab at once reached
// the footer's "Third-party notices" while React's streaming runtime still held the page back). The
// browser's keydown events and <main>'s state are fakes the test sets; the bindings in
// PendingContentFocus.tsx, LoadingSkeleton.tsx and AppShell.tsx are read from their sources (the
// unit tests render no React tree), and keyboard.spec.ts proves the behaviour in both browsers.

interface Shell {
  readonly main: EventTarget;
  focused: boolean;
  loading: boolean;
  /** The browser's next stop from main is the footer's link (or none), not a control of the page. */
  leaves: boolean;
  /** The observer callbacks registered and not stopped. */
  readonly observers: Set<() => void>;
  /** The pending timers, by handle: delay and callback. */
  readonly timers: Map<number, { readonly milliseconds: number; readonly callback: () => void }>;
  focusMoves: number;
  readonly targets: PendingContentTargets;
  /** The page is shown (the skeleton leaves <main>): every observer runs. */
  show(): void;
  /** Every pending timer fires. */
  expire(): void;
}

function shell(state: { readonly focused: boolean; readonly loading: boolean; readonly leaves?: boolean }): Shell {
  const observers = new Set<() => void>();
  const timers = new Map<number, { readonly milliseconds: number; readonly callback: () => void }>();
  let nextHandle = 1;
  const main = new EventTarget();
  const self: Shell = {
    main,
    focused: state.focused,
    loading: state.loading,
    leaves: state.leaves ?? true,
    observers,
    timers,
    focusMoves: 0,
    targets: {
      main,
      isFocused: () => self.focused,
      isLoading: () => self.loading,
      nextStopLeavesContent: () => self.leaves,
      observe: (callback) => {
        observers.add(callback);
        return () => observers.delete(callback);
      },
      focusFirstControl: () => {
        self.focusMoves += 1;
      },
      timers: {
        setTimeout: (callback, milliseconds) => {
          const handle = nextHandle;
          nextHandle += 1;
          timers.set(handle, { milliseconds, callback });
          return handle;
        },
        clearTimeout: (handle) => void timers.delete(handle as number),
      },
    },
    show: () => {
      self.loading = false;
      for (const callback of [...observers]) {
        callback();
      }
    },
    expire: () => {
      for (const [handle, timer] of [...timers]) {
        timers.delete(handle);
        timer.callback();
      }
    },
  };
  return self;
}

function keydown(key: string, modifiers: { readonly shiftKey?: boolean; readonly altKey?: boolean; readonly ctrlKey?: boolean; readonly metaKey?: boolean } = {}): Event {
  return Object.assign(new Event('keydown', { cancelable: true }), { key, shiftKey: false, altKey: false, ctrlKey: false, metaKey: false, ...modifiers });
}

interface CandidateState {
  readonly tabIndex?: number;
  readonly disabled?: boolean;
  readonly inert?: boolean;
  readonly visible?: boolean;
  /** A radio button of group `name`. */
  readonly radio?: { readonly name: string; readonly checked: boolean };
  /** Without `checkVisibility` (Safari before 17.4): only `getClientRects` tells. */
  readonly legacy?: boolean;
}

/** A candidate element: a tab index and its state, as `firstControl` reads them. */
function candidate(name: string, state: CandidateState = {}): ControlCandidate & { readonly label: string } {
  const visible = state.visible !== false;
  return {
    label: name,
    tabIndex: state.tabIndex ?? 0,
    ...(state.radio === undefined ? {} : { name: state.radio.name, checked: state.radio.checked }),
    matches: (selector) => (selector === ':disabled' && state.disabled === true) || (selector === 'input[type="radio"]' && state.radio !== undefined),
    closest: (selector) => (selector === '[inert]' && state.inert === true ? {} : null),
    ...(state.legacy === true ? {} : { checkVisibility: () => visible }),
    getClientRects: () => ({ length: visible ? 1 : 0 }),
  };
}

// ==================== TAB WHILE LOADING TESTS ====================

describe('Tab from main while its page is loading', () => {
  test('givenFocusOnMainAndPageLoading_whenTabPressed_thenTabHeldAndFirstControlFocusedOncePageShown', () => {
    // Given
    const page = shell({ focused: true, loading: true });
    holdTabUntilContentShown(page.targets);
    const tab = keydown('Tab');

    // When
    page.main.dispatchEvent(tab);

    // Then: the browser does not move focus to the footer; the page's first control gets it once shown
    assert.equal(tab.defaultPrevented, true);
    assert.equal(page.focusMoves, 0);
    page.show();
    assert.equal(page.focusMoves, 1);
    assert.equal(page.observers.size, 0, 'the wait ends with the page shown');
    assert.equal(page.timers.size, 0, 'the time limit is cleared');
  });

  test('givenTabHeld_whenPageTakesLongerThanTheLimit_thenTheBrowsersMoveIsMadeThenAndTheWaitEnds', () => {
    // Given: a slow console call or a stalled stream keeps the skeleton
    const page = shell({ focused: true, loading: true });
    holdTabUntilContentShown(page.targets);
    page.main.dispatchEvent(keydown('Tab'));
    assert.deepEqual([...page.timers.values()].map((timer) => timer.milliseconds), [HOLD_LIMIT_MS]);

    // When
    page.expire();
    page.show();

    // Then: one move, at the limit (the footer's link while the skeleton stays), none at the reveal
    assert.equal(page.focusMoves, 1);
    assert.equal(page.observers.size, 0);
    assert.ok(HOLD_LIMIT_MS >= 300 && HOLD_LIMIT_MS <= 1_000, 'the limit leaves room for React\'s 300 ms and stays short');
  });

  test('givenTabHeld_whenLimitReachedAfterFocusMovedElsewhere_thenFocusLeftWhereItIs', () => {
    // Given
    const page = shell({ focused: true, loading: true });
    holdTabUntilContentShown(page.targets);
    page.main.dispatchEvent(keydown('Tab'));
    page.focused = false;

    // When
    page.expire();

    // Then
    assert.equal(page.focusMoves, 0);
    assert.equal(page.observers.size, 0);
  });

  test('givenAControlOfThePageBeforeTheSkeleton_whenTabPressedOnMain_thenBrowsersOwnTab', () => {
    // Given: a nested segment loading below the page's own header
    const page = shell({ focused: true, loading: true, leaves: false });
    holdTabUntilContentShown(page.targets);
    const tab = keydown('Tab');

    // When
    page.main.dispatchEvent(tab);

    // Then
    assert.equal(tab.defaultPrevented, false);
    assert.equal(page.observers.size, 0);
    assert.equal(page.timers.size, 0);
  });

  test('givenTabHeld_whenMainChangesButSkeletonStays_thenStillWaiting', () => {
    // Given: an outer page shown with a nested segment still loading
    const page = shell({ focused: true, loading: true });
    holdTabUntilContentShown(page.targets);
    page.main.dispatchEvent(keydown('Tab'));

    // When
    for (const callback of [...page.observers]) {
      callback();
    }

    // Then
    assert.equal(page.focusMoves, 0);
    assert.equal(page.observers.size, 1);
  });

  test('givenTabHeld_whenAControlOfThePageComesBeforeTheSkeletonThatStays_thenItIsFocusedWithoutWaitingForTheLimit', () => {
    // Given: a nested segment: its parent's header arrives while its own skeleton stays
    const page = shell({ focused: true, loading: true });
    holdTabUntilContentShown(page.targets);
    page.main.dispatchEvent(keydown('Tab'));

    // When
    page.leaves = false;
    for (const callback of [...page.observers]) {
      callback();
    }

    // Then
    assert.equal(page.focusMoves, 1);
    assert.equal(page.observers.size, 0);
    assert.equal(page.timers.size, 0);
  });

  test('givenPageShown_whenTabPressedOnMain_thenBrowsersOwnTab', () => {
    // Given
    const page = shell({ focused: true, loading: false });
    holdTabUntilContentShown(page.targets);
    const tab = keydown('Tab');

    // When
    page.main.dispatchEvent(tab);

    // Then
    assert.equal(tab.defaultPrevented, false);
    assert.equal(page.observers.size, 0);
  });

  test('givenFocusOnAControlInMain_whenTabPressedWhileLoading_thenBrowsersOwnTab', () => {
    // Given: the keydown of a control inside <main> bubbles to it
    const page = shell({ focused: false, loading: true });
    holdTabUntilContentShown(page.targets);
    const tab = keydown('Tab');

    // When
    page.main.dispatchEvent(tab);

    // Then
    assert.equal(tab.defaultPrevented, false);
    assert.equal(page.observers.size, 0);
  });

  const modified: ReadonlyArray<readonly [string, Parameters<typeof keydown>[1]]> = [
    ['shift', { shiftKey: true }],
    ['alt', { altKey: true }],
    ['ctrl', { ctrlKey: true }],
    ['meta', { metaKey: true }],
  ];
  for (const [name, modifiers] of modified) {
    test(`givenPageLoading_whenTabPressedWith${name[0]?.toUpperCase() ?? ''}${name.slice(1)}_thenBrowsersOwnMove`, () => {
      // Given
      const page = shell({ focused: true, loading: true });
      holdTabUntilContentShown(page.targets);
      const key = keydown('Tab', modifiers);

      // When
      page.main.dispatchEvent(key);

      // Then
      assert.equal(key.defaultPrevented, false);
      assert.equal(page.observers.size, 0);
    });
  }

  test('givenPageLoading_whenOtherKeyPressedOnMain_thenNothingHeld', () => {
    // Given
    const page = shell({ focused: true, loading: true });
    holdTabUntilContentShown(page.targets);
    const key = keydown('ArrowDown');

    // When
    page.main.dispatchEvent(key);

    // Then
    assert.equal(key.defaultPrevented, false);
    assert.equal(page.observers.size, 0);
  });

  test('givenTabHeld_whenTabPressedAgain_thenSecondTabIsTheBrowsersAndWaitEnds', () => {
    // Given
    const page = shell({ focused: true, loading: true });
    holdTabUntilContentShown(page.targets);
    page.main.dispatchEvent(keydown('Tab'));
    const second = keydown('Tab');

    // When
    page.main.dispatchEvent(second);
    page.show();

    // Then: the user moved on; the page's arrival moves nothing
    assert.equal(second.defaultPrevented, false);
    assert.equal(page.focusMoves, 0);
  });

  test('givenTabHeld_whenShiftTabPressed_thenBackwardMoveIsTheBrowsersAndWaitEnds', () => {
    // Given
    const page = shell({ focused: true, loading: true });
    holdTabUntilContentShown(page.targets);
    page.main.dispatchEvent(keydown('Tab'));
    const back = keydown('Tab', { shiftKey: true });

    // When
    page.main.dispatchEvent(back);
    page.show();

    // Then
    assert.equal(back.defaultPrevented, false);
    assert.equal(page.focusMoves, 0);
  });

  test('givenTabHeld_whenFocusMovedElsewhereBeforePageShown_thenFocusLeftWhereItIs', () => {
    // Given: a click or the browser's own focus move during the wait
    const page = shell({ focused: true, loading: true });
    holdTabUntilContentShown(page.targets);
    page.main.dispatchEvent(keydown('Tab'));
    page.focused = false;

    // When
    page.show();

    // Then
    assert.equal(page.focusMoves, 0);
    assert.equal(page.observers.size, 0);
  });

  test('givenTabHeld_whenBindingRemoved_thenWaitStopsAndListenerGone', () => {
    // Given
    const page = shell({ focused: true, loading: true });
    const remove = holdTabUntilContentShown(page.targets);
    page.main.dispatchEvent(keydown('Tab'));

    // When
    remove();
    const later = keydown('Tab');
    page.main.dispatchEvent(later);

    // Then
    assert.equal(page.observers.size, 0);
    assert.equal(page.timers.size, 0);
    assert.equal(later.defaultPrevented, false);
  });
});

// ==================== FIRST CONTROL TESTS ====================

describe('the first control in main', () => {
  test('givenControlsInDocumentOrder_whenFirstControlSought_thenFirstTabStopReturned', () => {
    // Given: a skeleton's main tab index -1 element, a disabled button, an inert link, a hidden link
    const candidates = [
      candidate('negative', { tabIndex: -1 }),
      candidate('disabled', { disabled: true }),
      candidate('inert', { inert: true }),
      candidate('hidden', { visible: false }),
      candidate('breadcrumb'),
      candidate('footer'),
    ];

    // When
    const found = firstControl({ querySelectorAll: () => candidates });

    // Then
    assert.equal(found?.label, 'breadcrumb');
  });

  const legacy: ReadonlyArray<readonly [string, boolean, string | undefined]> = [
    ['Rendered', true, 'legacy'],
    ['NotRendered', false, undefined],
  ];
  for (const [name, visible, expected] of legacy) {
    test(`givenNoCheckVisibility${name}_whenFirstControlSought_thenLayoutBoxesDecide`, () => {
      // Given: Safari before 17.4 has no checkVisibility
      const candidates = [candidate('legacy', { legacy: true, visible })];

      // When
      const found = firstControl({ querySelectorAll: () => candidates });

      // Then
      assert.equal(found?.label, expected);
    });
  }

  test('givenARadioGroupWithACheckedButton_whenFirstControlSought_thenTheCheckedButton', () => {
    // Given: Tab enters a radio group on its checked button
    const candidates = [
      candidate('first', { radio: { name: 'environment', checked: false } }),
      candidate('other-group', { radio: { name: 'role', checked: true } }),
      candidate('checked', { radio: { name: 'environment', checked: true } }),
    ];

    // When
    const found = firstControl({ querySelectorAll: () => candidates });

    // Then
    assert.equal(found?.label, 'checked');
  });

  test('givenARadioGroupWithoutACheckedButton_whenFirstControlSought_thenItsFirstButton', () => {
    // Given
    const candidates = [
      candidate('first', { radio: { name: 'environment', checked: false } }),
      candidate('second', { radio: { name: 'environment', checked: false } }),
    ];

    // When
    const found = firstControl({ querySelectorAll: () => candidates });

    // Then
    assert.equal(found?.label, 'first');
  });

  test('givenNoTabStop_whenFirstControlSought_thenNull', () => {
    // Given / When
    const found = firstControl({ querySelectorAll: () => [candidate('negative', { tabIndex: -1 })] });

    // Then
    assert.equal(found, null);
  });

  test('givenTheSelector_whenRead_thenItNamesTheDashboardsKindsOfControl', () => {
    // Given
    let selector = '';

    // When
    firstControl({
      querySelectorAll: (asked) => {
        selector = asked;
        return [];
      },
    });

    // Then
    for (const kind of ['a[href]', 'button', 'input:not([type="hidden"])', 'select', 'textarea', 'summary', '[tabindex]']) {
      assert.ok(selector.split(', ').includes(kind), `the selector lacks ${kind}`);
    }
  });
});

// ==================== BINDING TESTS ====================

describe('the shell binding', () => {
  const read = (path: string): string => readFileSync(new URL(`../src/components/${path}`, import.meta.url), 'utf8');

  test('givenAppShellSource_whenRead_thenItRendersThePendingContentBindingBesideMain', () => {
    // Given / When
    const source = read('AppShell/AppShell.tsx');

    // Then
    assert.match(source, /<main id="main" tabIndex=\{-1\}/);
    assert.match(source, /<\/main>\s*<PendingContentFocus \/>/);
  });

  test('givenLoadingSkeletonSource_whenRead_thenItsRootCarriesTheMarkerTheBindingLooksFor', () => {
    // Given / When
    const source = read('LoadingSkeleton/LoadingSkeleton.tsx');

    // Then: in the server's HTML too (a JSX attribute, not set from an effect)
    assert.equal(LOADING_SKELETON_ATTRIBUTE, 'data-loading-skeleton');
    assert.match(source, /<div className=\{styles\['skeleton'\]\} data-loading-skeleton="">/);
  });

  test('givenPendingContentFocusSource_whenRead_thenItBindsMainTheSkeletonAndAMutationObserver', () => {
    // Given / When
    const source = read('AppShell/PendingContentFocus.tsx');

    // Then
    assert.match(source, /^'use client';/);
    assert.match(source, /document\.getElementById\('main'\)/);
    assert.match(source, /document\.activeElement === main/);
    assert.match(source, /main\.querySelector\(`\[\$\{LOADING_SKELETON_ATTRIBUTE\}\]`\) !== null/);
    assert.match(source, /observer\.observe\(main, \{ childList: true, subtree: true \}\)/);
    assert.match(source, /const FOOTER_SELECTOR = '#main > footer, #main \[data-after-page-content\]';/);
    assert.match(source, /stop === null \|\| stop\.closest\(FOOTER_SELECTOR\) !== null/);
    assert.match(source, /setTimeout: \(callback, milliseconds\) => window\.setTimeout\(callback, milliseconds\)/);
    assert.match(source, /main\.setAttribute\(BOUND_ATTRIBUTE, 'bound'\)/);
    assert.equal(BOUND_ATTRIBUTE, 'data-pending-content-focus');
  });

  test('givenAccountLayoutSource_whenRead_thenTheThemeChoiceFollowsThePageAndCountsAsAfterItsContent', () => {
    // Given / When: the account layout renders the theme choice after its page, outside the page's
    // loading boundary (it must work without JavaScript), so a Tab stop there leaves the page (D.1)
    const layoutSource = readFileSync(new URL('../src/app/(dashboard)/account/layout.tsx', import.meta.url), 'utf8');
    const choiceSource = read('ThemeChoice/ThemeChoice.tsx');

    // Then
    assert.match(layoutSource, /\{children\}\s*<ThemeChoice current=/);
    assert.match(choiceSource, /<section aria-labelledby="appearance" className=\{styles\['section'\]\} data-after-page-content="">/);
  });

  test('givenSiteFooterSource_whenRead_thenItIsTheFooterElementTheBindingTakesForTheEndOfThePage', () => {
    // Given / When
    const shellSource = read('AppShell/AppShell.tsx');
    const footerSource = read('SiteFooter/SiteFooter.tsx');

    // Then: SiteFooter is <main>'s last child and renders a <footer>
    assert.match(shellSource, /<SiteFooter \/>\s*<\/main>/);
    assert.match(footerSource, /<footer className=/);
  });
});
