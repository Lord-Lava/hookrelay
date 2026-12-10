'use client';

import { TriangleExclamationPoint } from 'lucide-react';
import { useEffect, useId, useRef } from 'react';
import type { ReactNode } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';

import { dialogCloseOutcome } from './close-event.ts';
import styles from './ConfirmDialog.module.css';

export interface ConfirmDialogProps {
  readonly open: boolean;
  /** Names the resource, for example "Remove Chen Wu from Acme Payments?". */
  readonly title: string;
  /** The exact effect (design section F.3). */
  readonly children: ReactNode;
  /** The danger button repeats the action ("Remove member"). */
  readonly confirmLabel: string;
  /** The present participle while the action runs ("Removing…"). */
  readonly pendingLabel: string;
  readonly pending: boolean;
  /** A failure keeps the dialog open with the message. */
  readonly error?: string | undefined;
  readonly onConfirm: () => void;
  readonly onCancel: () => void;
  /**
   * Runs once the dialog has closed because `open` became false, after the browser returned focus
   * to the trigger: the place to move focus elsewhere (the page's status message when the trigger
   * is gone), since nothing outside a modal dialog can take focus while it is open.
   */
  readonly onClosed?: () => void;
}

/**
 * The confirmation of every destructive action (docs/design/dashboard.md D-UI6 and D.10): a modal
 * dialog naming the resource and the effect, Cancel focused when it opens, Escape cancels, focus
 * trapped by the modal top layer and returned to the trigger by the browser when it closes. A close
 * that the browser makes on its own is reported as a cancel, so the parent's state follows it; a
 * close event delivered after the dialog was opened again belongs to the earlier opening and is
 * ignored (`close-event.ts`).
 */
export function ConfirmDialog({
  open,
  title,
  children,
  confirmLabel,
  pendingLabel,
  pending,
  error,
  onConfirm,
  onCancel,
  onClosed,
}: ConfirmDialogProps) {
  const dialog = useRef<HTMLDialogElement>(null);
  const cancel = useRef<HTMLButtonElement>(null);
  const titleId = useId();
  const bodyId = useId();

  useEffect(() => {
    const element = dialog.current;
    if (element === null) {
      return;
    }
    if (open && !element.open) {
      element.showModal();
      cancel.current?.focus();
    } else if (!open && element.open) {
      element.close();
    }
  }, [open]);

  return (
    <dialog
      ref={dialog}
      className={styles['dialog']}
      aria-labelledby={titleId}
      aria-describedby={bodyId}
      onCancel={(event) => {
        event.preventDefault();
        if (!pending) {
          onCancel();
        }
      }}
      onClose={(event) => {
        switch (dialogCloseOutcome(open, event.currentTarget.open)) {
          case 'stale':
            // An earlier opening's close, delivered after the dialog was opened again: ignore it.
            break;
          case 'browser-closed':
            // The browser closed it without a cancelable cancel event (a repeated close request, for
            // example): follow it, or the dialog could never open again.
            onCancel();
            break;
          case 'closed':
            onClosed?.();
            break;
        }
      }}
    >
      <h3 id={titleId} className={styles['title']}>
        <TriangleExclamationPoint className={styles['icon']} />
        <span>{title}</span>
      </h3>
      <div id={bodyId} className={styles['body']}>
        {children}
      </div>
      {error === undefined ? null : (
        <Banner tone="danger" role="alert">
          <p>{error}</p>
        </Banner>
      )}
      <div className={styles['actions']}>
        <button type="button" ref={cancel} className={button.secondary} disabled={pending} onClick={onCancel}>
          Cancel
        </button>
        <button type="button" className={button.danger} disabled={pending} onClick={onConfirm}>
          {pending ? pendingLabel : confirmLabel}
        </button>
      </div>
    </dialog>
  );
}
