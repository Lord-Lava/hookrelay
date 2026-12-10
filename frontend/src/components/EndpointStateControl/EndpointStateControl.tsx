'use client';

import { useState, useTransition } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { ConfirmDialog } from '#components/ConfirmDialog/ConfirmDialog.tsx';
import { useAnnounce } from '#components/PageStatus/PageStatus.tsx';
import type { FormState } from '#lib/form-state.ts';

import styles from './EndpointStateControl.module.css';

export interface EndpointStateControlProps {
  readonly enabled: boolean;
  readonly url: string;
  /** The Server Action: form data with `enabled` set to `true` or `false`. */
  readonly action: (formData: FormData) => Promise<FormState>;
}

/**
 * Enabling and disabling an endpoint (docs/design/dashboard.md E.15 and F.3): "Disable endpoint"
 * asks first in a {@link ConfirmDialog} (new events create no deliveries for it and queued ones
 * pause), "Enable endpoint" acts at once (reversible). The result appears in the page's status
 * region; a failure stays in the dialog, or next to the button when enabling.
 */
export function EndpointStateControl({ enabled, url, action }: EndpointStateControlProps) {
  const [open, setOpen] = useState(false);
  const [error, setError] = useState<string | undefined>(undefined);
  const [pending, startTransition] = useTransition();
  const announce = useAnnounce();

  function change(next: boolean): void {
    startTransition(async () => {
      const data = new FormData();
      data.set('enabled', String(next));
      const result = await action(data);
      if (result.status === 'error') {
        setError(result.message ?? 'The change was not made.');
        return;
      }
      setError(undefined);
      setOpen(false);
      announce(next ? 'Endpoint enabled. Queued deliveries resume.' : 'Endpoint disabled.');
    });
  }

  if (!enabled) {
    return (
      <div className={styles['control']}>
        <button type="button" className={button.secondary} disabled={pending} onClick={() => change(true)}>
          {pending ? 'Enabling…' : 'Enable endpoint'}
        </button>
        {error === undefined ? null : (
          <Banner tone="danger" role="alert">
            <p>{error}</p>
          </Banner>
        )}
      </div>
    );
  }
  return (
    <div className={styles['control']}>
      <button
        type="button"
        className={button.secondary}
        onClick={() => {
          setError(undefined);
          setOpen(true);
        }}
      >
        Disable endpoint
      </button>
      <ConfirmDialog
        open={open}
        title={`Disable the endpoint ${url}?`}
        confirmLabel="Disable endpoint"
        pendingLabel="Disabling…"
        pending={pending}
        error={error}
        onCancel={() => setOpen(false)}
        onConfirm={() => change(false)}
      >
        <p>
          New events create no deliveries for it and queued deliveries pause. A queued delivery whose retry window ends while the endpoint is
          disabled is dead-lettered. An attempt already in flight completes.
        </p>
      </ConfirmDialog>
    </div>
  );
}
