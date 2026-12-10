/**
 * What a confirmation dialog's `close` event means. The browser fires `close` as a task after the
 * dialog closed, so it can arrive after the dialog was opened again: Escape cancels (the parent sets
 * `open` to false and the dialog closes), and Enter on the trigger opens it again before the queued
 * event is delivered. That event belongs to the earlier opening and must not cancel the new one.
 *
 * - `stale`: the dialog is shown again (`dialog.open`), so the event is an earlier opening's; ignore it.
 * - `browser-closed`: the parent still wants it open, but the browser closed it without a cancelable
 *   cancel event (a repeated close request, for example); report a cancel, or it could never open again.
 * - `closed`: the close the parent asked for; focus may move on (`onClosed`).
 *
 * `IdleWarning` applies the same rule to its own dialog.
 */
export type DialogCloseOutcome = 'stale' | 'browser-closed' | 'closed';

/** `requested`: the dialog's `open` prop now; `shown`: `dialog.open` when the event is delivered. */
export function dialogCloseOutcome(requested: boolean, shown: boolean): DialogCloseOutcome {
  if (shown) {
    return 'stale';
  }
  return requested ? 'browser-closed' : 'closed';
}

/** The parts of a `<dialog>` element that `ConfirmDialog` drives (an `HTMLDialogElement` in the browser). */
export interface ModalDialog {
  readonly open: boolean;
  showModal(): void;
  close(): void;
}

/**
 * `ConfirmDialog`'s effect on `open`: shows the dialog as a modal and runs `focusCancel` when the
 * parent opens it, and closes it when the parent closes it.
 */
export function syncDialogOpen(open: boolean, dialog: ModalDialog, focusCancel: () => void): void {
  if (open && !dialog.open) {
    dialog.showModal();
    focusCancel();
  } else if (!open && dialog.open) {
    dialog.close();
  }
}

export interface DialogCloseHandlers {
  readonly onCancel: () => void;
  readonly onClosed?: (() => void) | undefined;
}

/** `ConfirmDialog`'s `close` event, delivered with the `open` prop of the latest render. */
export function handleDialogClose(open: boolean, dialog: Pick<ModalDialog, 'open'>, handlers: DialogCloseHandlers): void {
  switch (dialogCloseOutcome(open, dialog.open)) {
    case 'stale':
      // An earlier opening's close, delivered after the dialog was opened again: ignore it.
      break;
    case 'browser-closed':
      // The browser closed it without a cancelable cancel event (a repeated close request, for
      // example): follow it, or the dialog could never open again.
      handlers.onCancel();
      break;
    case 'closed':
      handlers.onClosed?.();
      break;
  }
}
