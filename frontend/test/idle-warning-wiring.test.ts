import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

import { dismissWarning, handleWarningClose, listenToBrowser } from '#components/IdleWarning/wiring.ts';
import type { IdleControls } from '#components/IdleWarning/wiring.ts';
import { HIDDEN } from '#lib/idle-session.ts';
import type { IdleView } from '#lib/idle-session.ts';

// IdleWarning's bindings of IdleMonitor to the browser (F.9 H; the review of the #73 fixes, L2 and
// L3): the wake and `online` events, and the warning dialog's cancel and close events, on real
// EventTargets and a dialog whose state the test sets. The binding in IdleWarning.tsx is read from
// its source (the unit tests render no React tree); the monitor's timing is test/idle-session.test.ts.

const IDLE: IdleView = { kind: 'warning', limit: 'idle', minutes: 2, pending: false, failed: false };
const ABSOLUTE: IdleView = { kind: 'warning', limit: 'absolute', minutes: 2, pending: false, failed: false };
const UNCONFIRMED: IdleView = { kind: 'unconfirmed', pending: false };

/** An IdleMonitor that records which of its methods were called. */
function recordingMonitor(): { readonly monitor: IdleControls; readonly calls: string[] } {
  const calls: string[] = [];
  return {
    calls,
    monitor: {
      resume: () => void calls.push('resume'),
      online: () => void calls.push('online'),
      extend: () => {
        calls.push('extend');
        return Promise.resolve();
      },
      dismissAbsolute: () => void calls.push('dismissAbsolute'),
      dismissUnconfirmed: () => void calls.push('dismissUnconfirmed'),
    },
  };
}

class FakeDocument extends EventTarget {
  visibilityState: DocumentVisibilityState = 'visible';
}

/** A `<dialog>` the browser has closed (`open` false) or shown again (`open` true). */
class FakeDialog {
  open: boolean;
  shows = 0;
  constructor(open: boolean) {
    this.open = open;
  }
  showModal(): void {
    this.open = true;
    this.shows += 1;
  }
}

function pageshow(persisted: boolean): Event {
  return Object.assign(new Event('pageshow'), { persisted });
}

// ==================== BROWSER EVENT TESTS ====================

describe('IdleWarning browser events', () => {
  test('givenListening_whenTheBrowserComesOnline_thenTheMonitorIsTold', () => {
    // Given
    const { monitor, calls } = recordingMonitor();
    const window = new EventTarget();
    listenToBrowser(monitor, { document: new FakeDocument(), window });

    // When
    window.dispatchEvent(new Event('online'));

    // Then
    assert.deepEqual(calls, ['online']);
  });

  test('givenListening_whenTheTabTurnsHiddenThenVisible_thenResumedOnceVisible', () => {
    // Given
    const { monitor, calls } = recordingMonitor();
    const document = new FakeDocument();
    listenToBrowser(monitor, { document, window: new EventTarget() });

    // When
    document.visibilityState = 'hidden';
    document.dispatchEvent(new Event('visibilitychange'));
    document.visibilityState = 'visible';
    document.dispatchEvent(new Event('visibilitychange'));

    // Then
    assert.deepEqual(calls, ['resume']);
  });

  test('givenListening_whenPageShownFreshThenRestoredFromTheBackForwardCache_thenResumedOnlyOnTheRestore', () => {
    // Given
    const { monitor, calls } = recordingMonitor();
    const window = new EventTarget();
    listenToBrowser(monitor, { document: new FakeDocument(), window });

    // When
    window.dispatchEvent(pageshow(false));
    window.dispatchEvent(pageshow(true));

    // Then
    assert.deepEqual(calls, ['resume']);
  });

  test('givenStoppedListening_whenEventsArrive_thenTheMonitorIsNotCalled', () => {
    // Given
    const { monitor, calls } = recordingMonitor();
    const document = new FakeDocument();
    const window = new EventTarget();
    const stop = listenToBrowser(monitor, { document, window });

    // When
    stop();
    window.dispatchEvent(new Event('online'));
    window.dispatchEvent(pageshow(true));
    document.dispatchEvent(new Event('visibilitychange'));

    // Then
    assert.deepEqual(calls, []);
  });
});

// ==================== DIALOG CLOSING TESTS ====================

describe('IdleWarning closing', () => {
  const dismissals: ReadonlyArray<readonly [form: string, view: IdleView, call: string]> = [
    ['IdleLimit', IDLE, 'extend'],
    ['AbsoluteLimit', ABSOLUTE, 'dismissAbsolute'],
    ['CouldNotCheck', UNCONFIRMED, 'dismissUnconfirmed'],
  ];
  for (const [form, view, call] of dismissals) {
    test(`givenWarningAt${form}_whenEscapePressed_thenItsDismissal`, () => {
      // Given
      const { monitor, calls } = recordingMonitor();

      // When
      dismissWarning(view, monitor);

      // Then
      assert.deepEqual(calls, [call]);
    });
  }

  test('givenIdleWarning_whenTheBrowserClosesItWithoutACancelableCancel_thenExtendedWithTheDialogShownAgain', () => {
    // Given: the warning shows, and the browser has closed the dialog on its own
    const { monitor, calls } = recordingMonitor();
    const dialog = new FakeDialog(false);

    // When: its close event arrives
    handleWarningClose(true, IDLE, dialog, monitor);

    // Then: carrying on, as Escape means, with the dialog shown while the extension runs
    assert.deepEqual(calls, ['extend']);
    assert.equal(dialog.open, true);
  });

  test('givenExtensionRunning_whenTheBrowserClosesTheWarning_thenShownAgainWithoutASecondRequest', () => {
    // Given: "Staying signed in…" (the monitor ignores a second extension while one runs)
    const { monitor, calls } = recordingMonitor();
    const dialog = new FakeDialog(false);

    // When
    handleWarningClose(true, { ...IDLE, pending: true }, dialog, monitor);

    // Then: the dialog follows the view, which still shows the pending extension
    assert.deepEqual(calls, ['extend']);
    assert.equal(dialog.shows, 1);
  });

  const closedAndHidden: ReadonlyArray<readonly [form: string, view: IdleView, call: string]> = [
    ['AbsoluteLimit', ABSOLUTE, 'dismissAbsolute'],
    ['CouldNotCheck', UNCONFIRMED, 'dismissUnconfirmed'],
  ];
  for (const [form, view, call] of closedAndHidden) {
    test(`givenWarningAt${form}_whenTheBrowserClosesIt_thenDismissedAndNotShownAgain`, () => {
      // Given
      const { monitor, calls } = recordingMonitor();
      const dialog = new FakeDialog(false);

      // When
      handleWarningClose(true, view, dialog, monitor);

      // Then: the dismissal hides the view, so the dialog stays closed
      assert.deepEqual(calls, [call]);
      assert.equal(dialog.shows, 0);
    });
  }

  test('givenWarningShownAgain_whenAnEarlierOpeningsCloseArrives_thenIgnored', () => {
    // Given: the component closed the dialog and opened it again for a new form, and the close
    // event of the earlier opening arrives while it is shown
    const { monitor, calls } = recordingMonitor();
    const dialog = new FakeDialog(true);

    // When
    handleWarningClose(true, ABSOLUTE, dialog, monitor);

    // Then
    assert.deepEqual(calls, []);
    assert.equal(dialog.shows, 0);
  });

  test('givenWarningRenderedBeforeItsEffectShowsTheDialog_whenAnEarlierOpeningsCloseArrives_thenIgnored', () => {
    // Given: a wake hid the warning (the effect closed the dialog, so the component no longer shows
    // it), and the post-wake answer has rendered the warning again, but the effect that shows the
    // dialog has not run yet when the earlier close event arrives (the e2e run of this batch)
    const { monitor, calls } = recordingMonitor();
    const dialog = new FakeDialog(false);

    // When
    handleWarningClose(false, IDLE, dialog, monitor);

    // Then: not the browser's close; no extension, and the effect shows the dialog as usual
    assert.deepEqual(calls, []);
    assert.equal(dialog.shows, 0);
  });

  test('givenHiddenView_whenTheComponentsOwnCloseArrives_thenNothingHappens', () => {
    // Given: the monitor hid the view and the component closed the dialog
    const { monitor, calls } = recordingMonitor();
    const dialog = new FakeDialog(false);

    // When
    handleWarningClose(false, HIDDEN, dialog, monitor);

    // Then
    assert.deepEqual(calls, []);
    assert.equal(dialog.shows, 0);
  });

  test('givenIdleWarningSource_whenBound_thenEventsAndDialogEventsReachTheWiring', () => {
    // Given
    const source = readFileSync(new URL('../src/components/IdleWarning/IdleWarning.tsx', import.meta.url), 'utf8');

    // When / Then: the monitor listens to the real document and window for as long as it runs; the
    // dialog's cancel and close events pass the latest view and the element, and the close event
    // whether the effect, which records the form it showed after each step, last showed the dialog
    assert.match(source, /const stopListening = listenToBrowser\(instance, \{ document, window \}\);\n\s*return \(\) => \{\n\s*stopListening\(\);\n\s*instance\.stop\(\);/);
    assert.match(source, /event\.preventDefault\(\);\n\s*dismissWarning\(view, monitor\.current\);/);
    assert.match(source, /onCancel=\{onCancel\}\n\s*onClose=\{\(event\) => handleWarningClose\(shownForm\.current !== null, view, event\.currentTarget, monitor\.current\)\}/);
    assert.match(source, /element\.close\(\);\n\s*\}\n\s*shownForm\.current = form;\n\s*\}, \[form\]\);/);
  });
});
