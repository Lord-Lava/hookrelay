'use client';

import { useCallback, useRef, useState, useTransition } from 'react';

import { button } from '#components/Button/Button.tsx';
import { ConfirmDialog } from '#components/ConfirmDialog/ConfirmDialog.tsx';
import { OneTimeSecret } from '#components/OneTimeSecret/OneTimeSecret.tsx';
import { useAnnounce, useClearPageStatus } from '#components/PageStatus/PageStatus.tsx';
import type { RotateSecretFormState } from '#lib/operations-form-state.ts';

import styles from './RotateSecretPanel.module.css';

export interface RotateSecretPanelProps {
  readonly url: string;
  /** The Server Action: no form data; the result holds the new secret once. */
  readonly action: (formData: FormData) => Promise<RotateSecretFormState>;
}

/**
 * The "Signing secret" section of an endpoint (docs/FRONTEND_PLAN.md F.6 H.5, design E.15 and
 * F.3): rotating asks first (the current secret stops working at once), then the new secret
 * replaces the section's text in a {@link OneTimeSecret}, outside every live region. The panel
 * appears only once the dialog has closed (a modal dialog keeps the page inert), so the panel's
 * own focus move to its warning succeeds. Done and leaving the page discard it; a reload never
 * shows it again.
 */
export function RotateSecretPanel({ url, action }: RotateSecretPanelProps) {
  const [open, setOpen] = useState(false);
  const [error, setError] = useState<string | undefined>(undefined);
  const [secret, setSecret] = useState<string | null>(null);
  const [pending, startTransition] = useTransition();
  const announce = useAnnounce();
  const clearPageStatus = useClearPageStatus();
  /** The new secret between the action's result and the dialog's close. */
  const rotated = useRef<string | null>(null);

  const shown = secret !== null;
  const done = useCallback(() => {
    if (shown) {
      announce('Signing secret rotated. The new secret is no longer shown.');
    }
    setSecret(null);
  }, [shown, announce]);

  function confirm(): void {
    clearPageStatus();
    startTransition(async () => {
      const { rotated: result, ...state } = await action(new FormData());
      if (result === undefined) {
        setError(state.message ?? 'The secret was not rotated.');
        return;
      }
      rotated.current = result.signingSecret;
      setError(undefined);
      setOpen(false);
    });
  }

  return (
    <section aria-labelledby="endpoint-signing-secret" className={styles['section']}>
      <h2 id="endpoint-signing-secret">Signing secret</h2>
      {/* Only a short line is announced: the secret stays out of every live region. */}
      <div role="status">{secret === null ? null : <p className="visuallyHidden">Signing secret rotated.</p>}</div>
      {secret === null ? (
        <>
          <p>The secret is shown only when it is created or rotated.</p>
          <div>
            <button
              type="button"
              className={button.secondary}
              onClick={() => {
                setError(undefined);
                setOpen(true);
              }}
            >
              Rotate signing secret
            </button>
          </div>
        </>
      ) : (
        <OneTimeSecret warning="Store this signing secret now; it cannot be shown again." label={`Signing secret of ${url}`} value={secret} onDone={done}>
          <p>Deliveries signed from now on use this secret. Update your receiver before it rejects them.</p>
        </OneTimeSecret>
      )}
      <ConfirmDialog
        open={open}
        title={`Rotate the signing secret of ${url}?`}
        confirmLabel="Rotate secret"
        pendingLabel="Rotating…"
        pending={pending}
        error={error}
        onCancel={() => setOpen(false)}
        onConfirm={confirm}
        onClosed={() => {
          if (rotated.current !== null) {
            setSecret(rotated.current);
            rotated.current = null;
          }
        }}
      >
        <p>
          The current secret stops working at once: deliveries signed after the rotation use the new secret, and your receiver rejects them
          until you update it. The new secret is shown once.
        </p>
      </ConfirmDialog>
    </section>
  );
}
