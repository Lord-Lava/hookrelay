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
 */
export type DialogCloseOutcome = 'stale' | 'browser-closed' | 'closed';

/** `requested`: the dialog's `open` prop now; `shown`: `dialog.open` when the event is delivered. */
export function dialogCloseOutcome(requested: boolean, shown: boolean): DialogCloseOutcome {
  if (shown) {
    return 'stale';
  }
  return requested ? 'browser-closed' : 'closed';
}
