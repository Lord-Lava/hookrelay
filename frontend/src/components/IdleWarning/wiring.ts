import { dialogCloseOutcome } from '#components/ConfirmDialog/close-event.ts';
import { escapeAction } from '#lib/idle-session.ts';
import type { IdleMonitor, IdleView } from '#lib/idle-session.ts';

/**
 * `IdleWarning`'s bindings of `IdleMonitor` to the browser, without React: the events that mean a
 * possible wake or a returning connection, and what closing the warning means. The targets are
 * parameters so the unit tests can drive them.
 */

/** The monitor's methods that the browser's events and the dialog's closing call. */
export type IdleControls = Pick<IdleMonitor, 'resume' | 'online' | 'extend' | 'dismissAbsolute' | 'dismissUnconfirmed'>;

interface Listenable {
  addEventListener(type: string, listener: (event: Event) => void): void;
  removeEventListener(type: string, listener: (event: Event) => void): void;
}

export interface BrowserEventTargets {
  readonly document: Listenable & { readonly visibilityState: DocumentVisibilityState };
  readonly window: Listenable;
}

/**
 * Resumes the monitor on `visibilitychange` to visible and on a persisted `pageshow` (a bfcache
 * restore), and tells it when the browser reports it is `online` again. Returns the function that
 * removes the listeners.
 */
export function listenToBrowser(monitor: Pick<IdleControls, 'resume' | 'online'>, targets: BrowserEventTargets): () => void {
  const onVisibilityChange = (): void => {
    if (targets.document.visibilityState === 'visible') {
      monitor.resume();
    }
  };
  const onPageShow = (event: Event): void => {
    if ('persisted' in event && event.persisted === true) {
      monitor.resume();
    }
  };
  const onOnline = (): void => monitor.online();
  targets.document.addEventListener('visibilitychange', onVisibilityChange);
  targets.window.addEventListener('pageshow', onPageShow);
  targets.window.addEventListener('online', onOnline);
  return () => {
    targets.document.removeEventListener('visibilitychange', onVisibilityChange);
    targets.window.removeEventListener('pageshow', onPageShow);
    targets.window.removeEventListener('online', onOnline);
  };
}

/**
 * Closing the warning (Escape, the dialog's `cancel` event): "Stay signed in" at the idle limit,
 * since closing it means carrying on; "Close" at the absolute limit; closing the could-not-check
 * dialog, whose automatic retries go on (`escapeAction`).
 */
export function dismissWarning(view: IdleView, monitor: IdleControls | null): void {
  switch (escapeAction(view)) {
    case 'extend':
      void monitor?.extend();
      break;
    case 'dismiss-absolute':
      monitor?.dismissAbsolute();
      break;
    case 'dismiss-unconfirmed':
      monitor?.dismissUnconfirmed();
      break;
    case 'none':
      break;
  }
}

/**
 * The warning's `close` event, by ConfirmDialog's rule (`close-event.ts`), where `requested` is
 * whether the component last showed the dialog (its effect's last step), not whether the view
 * shows a warning: the view comes from a Server Action's answer, so React runs the effect that
 * shows the dialog some time after it renders the view, and a close event of the earlier opening
 * can arrive in between, the dialog still closed. A close event delivered while the dialog is shown
 * again is an earlier opening's, and a close the component made itself needs nothing. A close the
 * browser made on its own while the component shows the dialog (a close request without a
 * cancelable cancel event, such as a repeated Escape) would leave the view `warning` with the dialog
 * closed: it counts as closing the warning ({@link dismissWarning}). At the idle limit that is the
 * extension, during which the dialog stays shown, as after Escape, so its outcome (a failure's
 * message, or the absolute limit's copy) is seen; the other forms' dismissals hide the view.
 */
export function handleWarningClose(
  requested: boolean,
  view: IdleView,
  dialog: { readonly open: boolean; showModal(): void },
  monitor: IdleControls | null,
): void {
  if (monitor === null || view.kind === 'hidden' || dialogCloseOutcome(requested, dialog.open) !== 'browser-closed') {
    return;
  }
  dismissWarning(view, monitor);
  if (escapeAction(view) === 'extend') {
    dialog.showModal();
  }
}
