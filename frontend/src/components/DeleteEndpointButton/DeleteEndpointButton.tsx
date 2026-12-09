'use client';

import { useState, useTransition } from 'react';

import { button, classes } from '#components/Button/Button.tsx';
import { ConfirmDialog } from '#components/ConfirmDialog/ConfirmDialog.tsx';
import type { FormState } from '#lib/form-state.ts';

export interface DeleteEndpointButtonProps {
  readonly url: string;
  /** The Server Action: it redirects to the endpoints list on success, else returns the error. */
  readonly action: (formData: FormData) => Promise<FormState>;
}

/**
 * Deleting an endpoint from its danger zone (docs/design/dashboard.md E.15, D-UI6 and F.3): the
 * dialog names the URL and the effect (queued deliveries are cancelled, history is kept, it cannot
 * be undone). On success the action redirects to the endpoints list, which says so; a failure
 * stays in the dialog.
 */
export function DeleteEndpointButton({ url, action }: DeleteEndpointButtonProps) {
  const [open, setOpen] = useState(false);
  const [error, setError] = useState<string | undefined>(undefined);
  const [pending, startTransition] = useTransition();

  function confirm(): void {
    startTransition(async () => {
      const result = await action(new FormData());
      if (result.status === 'error') {
        setError(result.message ?? 'The endpoint was not deleted.');
      }
    });
  }

  return (
    <>
      <button
        type="button"
        className={classes(button.ghostDanger)}
        onClick={() => {
          setError(undefined);
          setOpen(true);
        }}
      >
        Delete endpoint
      </button>
      <ConfirmDialog
        open={open}
        title={`Delete the endpoint ${url}?`}
        confirmLabel="Delete endpoint"
        pendingLabel="Deleting…"
        pending={pending}
        error={error}
        onCancel={() => setOpen(false)}
        onConfirm={confirm}
      >
        <p>
          Queued deliveries to this endpoint are cancelled and new events are no longer sent to it. A request already being sent may still
          arrive. Delivery history is kept. This cannot be undone.
        </p>
      </ConfirmDialog>
    </>
  );
}
