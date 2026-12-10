import assert from 'node:assert/strict';
import { describe, test } from 'node:test';

import { dialogCloseOutcome } from '#components/ConfirmDialog/close-event.ts';

// ConfirmDialog's close event (F.9: a stale close after Escape and an immediate reopen cancelled the
// new dialog in Chromium). The browser delivers `close` as a task after the dialog closed, so the
// event can reach the component after the dialog was shown again.

describe('dialogCloseOutcome', () => {
  // ==================== STALE CLOSE ====================

  test('givenDialogReopenedBeforeItsCloseEventArrives_whenCloseDelivered_thenIgnored', () => {
    // Given: Escape cancelled (open became false, the dialog closed), then Enter opened it again
    // (open is true, the dialog is shown) before the queued close event was delivered

    // When
    const outcome = dialogCloseOutcome(true, true);

    // Then: the event belongs to the earlier opening; the new dialog stays open
    assert.equal(outcome, 'stale');
  });

  test('givenRepeatedEscapeAndReopen_whenEachStaleCloseDelivered_thenNoneCancelsTheShownDialog', () => {
    // Given: three Escape-then-Enter rounds in a row; each round's close event arrives once the
    // dialog is shown again
    const outcomes = [1, 2, 3].map(() => dialogCloseOutcome(true, true));

    // Then
    assert.deepEqual(outcomes, ['stale', 'stale', 'stale']);
  });

  // ==================== CLOSES THAT COUNT ====================

  test('givenParentStillWantsItOpen_whenBrowserClosedTheDialog_thenReportedAsCancel', () => {
    // Given: open is true but the dialog is not shown: the browser closed it without a cancelable
    // cancel event

    // When
    const outcome = dialogCloseOutcome(true, false);

    // Then
    assert.equal(outcome, 'browser-closed');
  });

  test('givenParentClosedTheDialog_whenCloseDelivered_thenClosed', () => {
    // Given: open is false and the dialog is not shown: the close the parent asked for

    // When
    const outcome = dialogCloseOutcome(false, false);

    // Then: focus may move on
    assert.equal(outcome, 'closed');
  });
});
