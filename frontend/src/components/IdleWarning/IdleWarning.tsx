'use client';

import { Clock } from 'lucide-react';
import { useEffect, useEffectEvent, useId, useRef, useState } from 'react';
import type { SyntheticEvent } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { browserClocks, escapeAction, HIDDEN, IdleMonitor, minutesText, sessionEndedUrl } from '#lib/idle-session.ts';
import type { IdleDeadline, IdleView } from '#lib/idle-session.ts';

import styles from './IdleWarning.module.css';

export interface IdleWarningProps {
  /** The layout's server-calculated remaining time, or `ended`; the first check follows at once. */
  readonly initial: IdleDeadline;
  /** The read-only `getIdleDeadline()` Server Action. */
  readonly readDeadline: () => Promise<IdleDeadline>;
  /** The `extendSession()` Server Action. */
  readonly extend: () => Promise<IdleDeadline>;
}

/** The sign-out form of the account menu (a plain POST, so it works whatever the dialog's state). */
function SignOutButton({ label, disabled }: { readonly label: string; readonly disabled: boolean }) {
  return (
    <form method="post" action="/auth/logout" className={styles['form']}>
      <button type="submit" className={button.secondary} disabled={disabled}>
        {label}
      </button>
    </form>
  );
}

/**
 * The session's time-limit warning (docs/design/dashboard.md D.20; FRONTEND_PLAN F.9 H; WCAG 2.2.1):
 * a modal `<dialog>` two minutes before the earlier of the idle and absolute expiries, with the
 * minutes the server's duration gives. At the idle limit: "Stay signed in" (focused when it opens;
 * Escape does the same, since closing the warning means carrying on) and "Sign out". At the
 * absolute limit, which nothing can move: "Sign out now" and "Close" (focused; Escape closes). When
 * the server cannot be asked, "Try again" instead of treating the session as ended. The modal top
 * layer makes the page inert (Tab moves between the dialog's controls and the browser's own
 * interface), the browser returns focus to where it was when the dialog closes, and the title and
 * body are its accessible name and description, read when focus moves in. While a request runs the
 * focused button stays focusable (`aria-disabled`), so focus never falls to the page; when the
 * dialog changes form while open (the absolute limit after "Stay signed in", or a failed check) it
 * is closed and opened again, so the new title and text are announced. The timing is
 * `IdleMonitor`'s (`#lib/idle-session.ts`).
 */
export function IdleWarning({ initial, readDeadline, extend }: IdleWarningProps) {
  const [view, setView] = useState<IdleView>(HIDDEN);
  /** The first check has answered: `data-deadline-read="done"`, which the e2e tests wait for. */
  const [checked, setChecked] = useState(false);
  const monitor = useRef<IdleMonitor | null>(null);
  const dialog = useRef<HTMLDialogElement>(null);
  const focusTarget = useRef<HTMLButtonElement>(null);
  const titleId = useId();
  const bodyId = useId();

  // The first render's props: the layout's value and the two Server Action references.
  const startMonitor = useEffectEvent((): IdleMonitor => {
    const instance = new IdleMonitor({
      ...browserClocks(),
      isVisible: () => document.visibilityState === 'visible',
      timers: {
        setTimeout: (callback, milliseconds) => window.setTimeout(callback, milliseconds),
        clearTimeout: (handle) => window.clearTimeout(handle as number),
        setInterval: (callback, milliseconds) => window.setInterval(callback, milliseconds),
        clearInterval: (handle) => window.clearInterval(handle as number),
      },
      readDeadline,
      extend,
      render: setView,
      checked: () => setChecked(true),
      sessionEnded: () => window.location.assign(sessionEndedUrl(window.location.pathname + window.location.search)),
    });
    instance.start(initial);
    return instance;
  });

  useEffect(() => {
    const instance = startMonitor();
    monitor.current = instance;
    const onVisibilityChange = (): void => {
      if (document.visibilityState === 'visible') {
        instance.resume();
      }
    };
    const onPageShow = (event: PageTransitionEvent): void => {
      if (event.persisted) {
        instance.resume();
      }
    };
    const onOnline = (): void => instance.online();
    document.addEventListener('visibilitychange', onVisibilityChange);
    window.addEventListener('pageshow', onPageShow);
    window.addEventListener('online', onOnline);
    return () => {
      document.removeEventListener('visibilitychange', onVisibilityChange);
      window.removeEventListener('pageshow', onPageShow);
      window.removeEventListener('online', onOnline);
      instance.stop();
      monitor.current = null;
    };
  }, []);

  const open = view.kind !== 'hidden';
  const form = view.kind === 'hidden' ? null : view.kind === 'warning' ? `warning-${view.limit}` : 'unconfirmed';
  const shownForm = useRef<string | null>(null);
  useEffect(() => {
    const element = dialog.current;
    if (element === null) {
      return;
    }
    if (form !== null && element.open && shownForm.current !== form) {
      // A new form while open: close and open again, so the title and text are announced anew.
      element.close();
    }
    if (form !== null && !element.open) {
      // The native autofocus attribute (design D.20): showModal's focusing steps go straight to the
      // dialog's own choice, never through "Sign out" first. React's autoFocus would only call
      // focus() when the button mounts, before the dialog is open.
      focusTarget.current?.setAttribute('autofocus', '');
      element.showModal();
      focusTarget.current?.focus();
    } else if (form === null && element.open) {
      element.close();
    }
    shownForm.current = form;
  }, [form]);

  // A variant change while open (the absolute limit after "Stay signed in") or a button that was
  // disabled while pending can leave focus on nothing: put it back on the dialog's first choice.
  useEffect(() => {
    const element = dialog.current;
    if (open && element !== null && !element.contains(document.activeElement)) {
      focusTarget.current?.focus();
    }
  });

  const onCancel = (event: SyntheticEvent<HTMLDialogElement>): void => {
    event.preventDefault();
    const current = monitor.current;
    switch (escapeAction(view)) {
      case 'extend':
        void current?.extend();
        break;
      case 'dismiss-absolute':
        current?.dismissAbsolute();
        break;
      case 'dismiss-unconfirmed':
        current?.dismissUnconfirmed();
        break;
      case 'none':
        break;
    }
  };

  return (
    <dialog
      ref={dialog}
      className={styles['dialog']}
      aria-labelledby={open ? titleId : undefined}
      aria-describedby={open ? bodyId : undefined}
      onCancel={onCancel}
      data-idle-warning=""
      data-deadline-read={checked ? 'done' : 'pending'}
    >
      {view.kind === 'hidden' ? null : (
        <>
          <h3 id={titleId} className={styles['title']}>
            <Clock className={styles['icon']} />
            <span>{view.kind === 'warning' ? 'Your session is about to end' : 'We could not check your session'}</span>
          </h3>
          <p id={bodyId}>
            {view.kind === 'unconfirmed'
              ? 'You may still be signed in. Check your connection, then try again.'
              : view.limit === 'idle'
                ? `You will be signed out in ${minutesText(view.minutes)} because you have been inactive.`
                : `Your session reaches its maximum length in ${minutesText(view.minutes)}. Sign in again to continue.`}
          </p>
          {view.kind === 'warning' && view.failed ? (
            <Banner tone="danger" role="alert">
              <p>We could not keep you signed in. Check your connection, then try again.</p>
            </Banner>
          ) : null}
          <div className={styles['actions']}>
            {view.kind === 'unconfirmed' ? (
              <>
                <SignOutButton label="Sign out" disabled={view.pending} />
                <button type="button" ref={focusTarget} className={button.primary} aria-disabled={view.pending} onClick={() => monitor.current?.retry()}>
                  {view.pending ? 'Checking…' : 'Try again'}
                </button>
              </>
            ) : view.limit === 'idle' ? (
              <>
                <SignOutButton label="Sign out" disabled={view.pending} />
                <button type="button" ref={focusTarget} className={button.primary} aria-disabled={view.pending} onClick={() => void monitor.current?.extend()}>
                  {view.pending ? 'Staying signed in…' : 'Stay signed in'}
                </button>
              </>
            ) : (
              <>
                <SignOutButton label="Sign out now" disabled={false} />
                <button type="button" ref={focusTarget} className={button.secondary} onClick={() => monitor.current?.dismissAbsolute()}>
                  Close
                </button>
              </>
            )}
          </div>
        </>
      )}
    </dialog>
  );
}
