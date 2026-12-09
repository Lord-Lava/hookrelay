import assert from 'node:assert/strict';
import { beforeEach, describe, test } from 'node:test';

import { discardOnLeave } from '#components/OneTimeSecret/discard-on-leave.ts';

// Leaving a page with a one-time value (docs/design/dashboard.md D.12, F.5 review S1): the value is
// discarded by an update committed before the `pagehide` listener returns, since the browser may
// freeze the page into its back-forward cache right after it, and again on a `pageshow` from that
// cache. `page` stands in for the window, and `commit` for React's `flushSync`.

/** What happened, in order: `commit` while the commit runs its update, `discard` for each discard. */
let events: string[];
let committing: boolean;
let page: EventTarget;

function discard(): void {
  events.push(committing ? 'discard inside commit' : 'discard outside commit');
}

function commit(update: () => void): void {
  committing = true;
  try {
    update();
  } finally {
    committing = false;
  }
  events.push('committed');
}

function pageTransition(type: 'pagehide' | 'pageshow', persisted: boolean): Event {
  return Object.assign(new Event(type), { persisted });
}

beforeEach(() => {
  events = [];
  committing = false;
  page = new EventTarget();
});

// ==================== LEAVING THE PAGE ====================

describe('discardOnLeave', () => {
  const departures: ReadonlyArray<readonly [departure: string, persisted: boolean]> = [
    ['PageUnloaded', false],
    ['PageFrozenIntoBackForwardCache', true],
  ];
  for (const [departure, persisted] of departures) {
    test(`givenShownValue_when${departure}_thenDiscardCommittedBeforePagehideListenerReturns`, () => {
      // Given
      discardOnLeave(page, discard, commit);

      // When
      page.dispatchEvent(pageTransition('pagehide', persisted));

      // Then: discarded inside the synchronous commit, and committed before dispatchEvent returned
      assert.deepEqual(events, ['discard inside commit', 'committed']);
    });
  }

  test('givenPageRestoredFromBackForwardCache_whenPageshowFired_thenDiscardCommitted', () => {
    // Given
    discardOnLeave(page, discard, commit);

    // When
    page.dispatchEvent(pageTransition('pageshow', true));

    // Then
    assert.deepEqual(events, ['discard inside commit', 'committed']);
  });

  test('givenPageFreshlyLoaded_whenPageshowFired_thenNothingDiscarded', () => {
    // Given
    discardOnLeave(page, discard, commit);

    // When: the first pageshow of a page load, not from the cache
    page.dispatchEvent(pageTransition('pageshow', false));
    page.dispatchEvent(new Event('pageshow'));

    // Then
    assert.deepEqual(events, []);
  });

  test('givenListenersRemoved_whenPageLeftAndRestored_thenNothingDiscarded', () => {
    // Given: the panel was closed (Done) before the page was left
    const remove = discardOnLeave(page, discard, commit);
    remove();

    // When
    page.dispatchEvent(pageTransition('pagehide', true));
    page.dispatchEvent(pageTransition('pageshow', true));

    // Then
    assert.deepEqual(events, []);
  });
});
