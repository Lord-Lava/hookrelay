import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

import { firstControl, holdTabUntilContentShown, LOADING_SKELETON_ATTRIBUTE } from '#components/AppShell/pending-content.ts';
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
  /** The observer callbacks registered and not stopped. */
  readonly observers: Set<() => void>;
  focusMoves: number;
  readonly targets: PendingContentTargets;
  /** The page is shown (the skeleton leaves <main>): every observer runs. */
  show(): void;
}

function shell(state: { readonly focused: boolean; readonly loading: boolean }): Shell {
  const observers = new Set<() => void>();
  const main = new EventTarget();
  const self: Shell = {
    main,
    focused: state.focused,
    loading: state.loading,
    observers,
    focusMoves: 0,
    targets: {
      main,
      isFocused: () => self.focused,
      isLoading: () => self.loading,
      observe: (callback) => {
        observers.add(callback);
        return () => observers.delete(callback);
      },
      focusFirstControl: () => {
        self.focusMoves += 1;
      },
    },
    show: () => {
      self.loading = false;
      for (const callback of [...observers]) {
        callback();
      }
    },
  };
  return self;
}

function keydown(key: string, modifiers: { readonly shiftKey?: boolean; readonly altKey?: boolean; readonly ctrlKey?: boolean; readonly metaKey?: boolean } = {}): Event {
  return Object.assign(new Event('keydown', { cancelable: true }), { key, shiftKey: false, altKey: false, ctrlKey: false, metaKey: false, ...modifiers });
}

/** A candidate element: a tab index and its state, as `firstControl` reads them. */
function candidate(name: string, state: { readonly tabIndex?: number; readonly disabled?: boolean; readonly inert?: boolean; readonly visible?: boolean } = {}): ControlCandidate & { readonly name: string } {
  return {
    name,
    tabIndex: state.tabIndex ?? 0,
    matches: (selector) => selector === ':disabled' && state.disabled === true,
    closest: (selector) => (selector === '[inert]' && state.inert === true ? {} : null),
    checkVisibility: () => state.visible !== false,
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
    assert.equal(found?.name, 'breadcrumb');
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
  });
});
