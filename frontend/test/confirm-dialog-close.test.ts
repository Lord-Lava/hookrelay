import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { describe, test } from 'node:test';

import { dialogCloseOutcome, handleDialogClose, syncDialogOpen } from '#components/ConfirmDialog/close-event.ts';
import type { ModalDialog } from '#components/ConfirmDialog/close-event.ts';

// ConfirmDialog's close event (F.9: a stale close after Escape and an immediate reopen cancelled the
// new dialog in Chromium). The browser delivers `close` as a task after the dialog closed, so the
// event can reach the component after the dialog was shown again. The rule, then the component's
// effect and close handler on a dialog whose close events the test delivers, then the binding in
// ConfirmDialog.tsx, read from its source (the unit tests render no React tree).

/** A `<dialog>`: `close()`, and a close the browser makes on its own, queue a `close` event. */
class FakeDialog implements ModalDialog {
  open = false;
  queuedCloseEvents = 0;

  showModal(): void {
    assert.equal(this.open, false, 'showModal() on an open dialog throws');
    this.open = true;
  }

  close(): void {
    if (this.open) {
      this.open = false;
      this.queuedCloseEvents += 1;
    }
  }

  /** The browser closes the dialog without a cancelable cancel event (a repeated close request). */
  closedByTheBrowser(): void {
    this.close();
  }
}

/**
 * A ConfirmDialog and its parent: the parent's `open` state, the component's effect on it, its
 * `close` handler with the latest `open`, and a Cancel that sets `open` to false as the parents do.
 */
function mounted(): {
  readonly dialog: FakeDialog;
  readonly calls: string[];
  setOpen: (open: boolean) => void;
  isOpen: () => boolean;
  escape: () => void;
  deliverClose: () => void;
} {
  const dialog = new FakeDialog();
  const calls: string[] = [];
  let open = false;
  const setOpen = (value: boolean): void => {
    open = value;
    syncDialogOpen(open, dialog, () => calls.push('focus Cancel'));
  };
  const onCancel = (): void => {
    calls.push('onCancel');
    setOpen(false);
  };
  return {
    dialog,
    calls,
    setOpen,
    isOpen: () => open,
    // the cancelable cancel event of Escape: ConfirmDialog prevents it and reports a cancel
    escape: onCancel,
    deliverClose: () => {
      assert.ok(dialog.queuedCloseEvents > 0, 'no close event is queued');
      dialog.queuedCloseEvents -= 1;
      handleDialogClose(open, dialog, { onCancel, onClosed: () => calls.push('onClosed') });
    },
  };
}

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

  test('givenDialogStillShownAfterTheParentClosedIt_whenAnEarlierCloseDelivered_thenIgnored', () => {
    // Given: open is false, but the dialog is still shown when an earlier opening's close event
    // arrives: the close the parent asked for has not happened yet

    // When
    const outcome = dialogCloseOutcome(false, true);

    // Then: not the parent's close, so focus does not move on yet; that close's own event follows
    assert.equal(outcome, 'stale');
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

describe('ConfirmDialog close handling', () => {
  // ==================== COMPONENT WIRING TESTS ====================

  test('givenEscapeThenImmediateReopen_whenTheEarlierCloseArrives_thenTheReopenedDialogStaysOpen', () => {
    // Given: opened, Escape, and Enter on the trigger again before the close event is delivered
    const component = mounted();
    component.setOpen(true);
    component.escape();
    component.setOpen(true);

    // When
    component.deliverClose();

    // Then: shown, still wanted open, and no second cancel
    assert.equal(component.dialog.open, true);
    assert.equal(component.isOpen(), true);
    assert.deepEqual(component.calls, ['focus Cancel', 'onCancel', 'focus Cancel']);
  });

  test('givenOpenDialog_whenTheBrowserClosesItWithoutACancelableCancel_thenCancelReportedAndItOpensAgain', () => {
    // Given
    const component = mounted();
    component.setOpen(true);

    // When: the browser closes it on its own, then its close event arrives while open is still true
    component.dialog.closedByTheBrowser();
    component.deliverClose();

    // Then: the parent follows it, so the trigger can open the dialog again
    assert.equal(component.isOpen(), false);
    assert.deepEqual(component.calls, ['focus Cancel', 'onCancel']);
    component.setOpen(true);
    assert.equal(component.dialog.open, true);
  });

  test('givenParentClosedTheDialog_whenItsCloseArrives_thenOnClosedRunsOnce', () => {
    // Given: the action finished and the parent closed the dialog
    const component = mounted();
    component.setOpen(true);
    component.setOpen(false);

    // When
    component.deliverClose();

    // Then: focus may move on; no cancel is reported
    assert.equal(component.dialog.open, false);
    assert.deepEqual(component.calls, ['focus Cancel', 'onClosed']);
  });

  test('givenConfirmDialogSource_whenBound_thenEffectAndCloseHandlerGetTheOpenPropAndTheElement', () => {
    // Given
    const source = readFileSync(new URL('../src/components/ConfirmDialog/ConfirmDialog.tsx', import.meta.url), 'utf8');

    // When / Then: the effect follows `open`, and the close event's handler reads `open` of the
    // latest render and the dialog element the event was delivered to, in that order
    assert.match(source, /syncDialogOpen\(open, element, \(\) => cancel\.current\?\.focus\(\)\);\n\s*\}\n\s*\}, \[open\]\);/);
    assert.match(source, /onClose=\{\(event\) => handleDialogClose\(open, event\.currentTarget, \{ onCancel, onClosed \}\)\}/);
  });
});
