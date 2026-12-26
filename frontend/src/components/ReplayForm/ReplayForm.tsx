'use client';

import { useActionState, useCallback, useEffect, useRef, useState } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { ConfirmDialog } from '#components/ConfirmDialog/ConfirmDialog.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { TextField } from '#components/Field/Field.tsx';
import Link from '#components/Link/Link.tsx';
import { IDLE_REPLAY_STATE, reasonToKeep } from '#lib/operations-form-state.ts';
import type { ReplayOutcome, ReplayState } from '#lib/operations-form-state.ts';
import { brand } from '#lib/brand.ts';

import styles from './ReplayForm.module.css';

export interface ReplayFormProps {
  /** Only for a dead-lettered delivery: otherwise only the latest outcome stays on the page. */
  readonly replayable: boolean;
  /** The UUID the page generated when it rendered: the same form sent twice is one replay. */
  readonly idempotencyKey: string;
  readonly deliveryId: string;
  readonly destinationUrl: string;
  /** The delivery's endpoint, offered when the backend refuses the replay because it is disabled. */
  readonly endpointHref: string;
  /** The Server Action: the form data only (key and reason), never an earlier outcome. */
  readonly action: (formData: FormData) => Promise<ReplayOutcome>;
}

function outcomeBanner(outcome: ReplayOutcome, endpointHref: string) {
  switch (outcome.kind) {
    case 'idle':
    case 'invalid':
      return null;
    case 'started':
      return (
        <Banner tone="success">
          <p>Replay started: cycle {outcome.cycleNumber}.</p>
        </Banner>
      );
    case 'already-started':
      return (
        <Banner tone="info">
          <p>This replay was already started: cycle {outcome.cycleNumber}.</p>
        </Banner>
      );
    case 'refused':
      return (
        <Banner tone={outcome.tone}>
          <p>{outcome.message}</p>
          {outcome.endpointDisabled === true ? (
            <p>
              <Link href={endpointHref}>Open the endpoint</Link>
            </p>
          ) : null}
        </Banner>
      );
  }
}

/**
 * The replay of a dead-lettered delivery (docs/FRONTEND_PLAN.md F.6 H.4, design E.17 and F.3),
 * rendered only for roles with DELIVERY_REPLAY. The form carries the page's idempotency key (hidden)
 * and an optional reason of at most 160 characters; "Replay delivery" asks first and then submits
 * the form, whose Server Action sends `Idempotency-Key`. The outcome ("Replay started: cycle N",
 * "This replay was already started: cycle N", the backend's conflict, the wait of a 429) appears in
 * a status region that takes focus, and stays when the delivery is no longer dead-lettered. A reason
 * the server refuses gets the error summary of design D.9, which takes focus. After any outcome but
 * a new cycle the field keeps the reason that was sent, so a retry sends the same key with the same
 * reason (React resets the form after an action; the default value is the reason sent).
 */
export function ReplayForm({ replayable, idempotencyKey, deliveryId, destinationUrl, endpointHref, action }: ReplayFormProps) {
  const form = useRef<HTMLFormElement>(null);
  const status = useRef<HTMLDivElement>(null);
  const [open, setOpen] = useState(false);
  const submit = useCallback(
    async (_previous: ReplayState, formData: FormData): Promise<ReplayState> => {
      const reason = formData.get('reason');
      return { outcome: await action(formData), reason: typeof reason === 'string' ? reason : '' };
    },
    [action],
  );
  const [state, formAction, pending] = useActionState(submit, IDLE_REPLAY_STATE);
  const outcome = state.outcome;
  const reasonError = outcome.kind === 'invalid' ? outcome.message : undefined;

  useEffect(() => {
    if (outcome.kind !== 'idle' && outcome.kind !== 'invalid') {
      status.current?.focus();
    }
  }, [outcome]);

  const banner = outcomeBanner(outcome, endpointHref);
  return (
    <>
      <div ref={status} tabIndex={-1} role="status" className={styles['status']}>
        {banner}
      </div>
      {replayable ? (
        <section aria-labelledby="delivery-replay" className={styles['section']}>
          <h2 id="delivery-replay">Replay</h2>
          {reasonError === undefined ? null : <ErrorSummary result={state} errors={[['replay-reason', reasonError]]} />}
          <form ref={form} action={formAction} className={styles['form']} noValidate>
            <input type="hidden" name="idempotencyKey" value={idempotencyKey} />
            <TextField
              id="replay-reason"
              name="reason"
              label="Reason (optional)"
              hint="Stored with the new cycle and in the audit log. Up to 160 characters."
              error={reasonError}
              defaultValue={reasonToKeep(state)}
              maxLength={160}
              autoComplete="off"
            />
            <div>
              <button type="button" className={button.primary} disabled={pending} onClick={() => setOpen(true)}>
                {pending ? 'Replaying…' : 'Replay delivery'}
              </button>
            </div>
          </form>
          <ConfirmDialog
            open={open}
            title={`Replay delivery ${deliveryId.slice(0, 8)}…?`}
            confirmLabel="Replay delivery"
            pendingLabel="Replaying…"
            pending={pending}
            onCancel={() => setOpen(false)}
            onConfirm={() => {
              setOpen(false);
              form.current?.requestSubmit();
            }}
          >
            <p>
              {brand.productName} sends the event to <span className={styles['url']}>{destinationUrl}</span> again in a new delivery cycle. Your receiver
              may get it more than once; deduplicate by the webhook-id header.
            </p>
          </ConfirmDialog>
        </section>
      ) : null}
    </>
  );
}
