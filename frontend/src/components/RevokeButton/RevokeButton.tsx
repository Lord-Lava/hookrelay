'use client';

import { useState, useTransition } from 'react';

import { button, classes } from '#components/Button/Button.tsx';
import { ConfirmDialog } from '#components/ConfirmDialog/ConfirmDialog.tsx';
import type { FormState } from '#lib/form-state.ts';

export interface RevokeButtonProps {
  /** Names the row for assistive technology ("Revoke" + " billing job", visually hidden). */
  readonly resourceName: string;
  /** The dialog's title, naming the resource (design section F.3). */
  readonly title: string;
  /** The exact effect (design section F.3). */
  readonly effect: string;
  readonly confirmLabel: string;
  readonly pendingLabel: string;
  /** Calls the Server Action; an error result keeps the dialog open with its message. */
  readonly revoke: () => Promise<FormState>;
  /** After success: the page's status message (the trigger may no longer exist). */
  readonly onRevoked: () => void;
}

/**
 * A row's revocation (docs/FRONTEND_PLAN.md F.5 D, design D-UI6 and D.10): the trigger opens a
 * modal {@link ConfirmDialog} that names the resource and the effect, with Cancel focused, focus
 * trapped and restored; the danger button repeats the action. Without JavaScript the trigger does
 * nothing, and the Server Action and the backend check again regardless.
 */
export function RevokeButton({ resourceName, title, effect, confirmLabel, pendingLabel, revoke, onRevoked }: RevokeButtonProps) {
  const [open, setOpen] = useState(false);
  const [error, setError] = useState<string | undefined>(undefined);
  const [pending, startTransition] = useTransition();

  function confirm(): void {
    startTransition(async () => {
      const result = await revoke();
      if (result.status === 'error') {
        setError(result.message ?? 'The change was not made.');
        return;
      }
      setOpen(false);
      onRevoked();
    });
  }

  return (
    <>
      <button
        type="button"
        className={classes(button.ghostDanger, button.compact)}
        onClick={() => {
          setError(undefined);
          setOpen(true);
        }}
      >
        Revoke<span className="visuallyHidden"> {resourceName}</span>
      </button>
      <ConfirmDialog
        open={open}
        title={title}
        confirmLabel={confirmLabel}
        pendingLabel={pendingLabel}
        pending={pending}
        error={error}
        onCancel={() => setOpen(false)}
        onConfirm={confirm}
      >
        <p>{effect}</p>
      </ConfirmDialog>
    </>
  );
}
