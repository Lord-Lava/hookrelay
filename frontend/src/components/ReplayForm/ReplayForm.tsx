'use client';

import { useActionState, useCallback, useEffect, useRef, useState } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { ConfirmDialog } from '#components/ConfirmDialog/ConfirmDialog.tsx';
import { TextField } from '#components/Field/Field.tsx';
import Link from '#components/Link/Link.tsx';
import { IDLE_REPLAY } from '#lib/operations-form-state.ts';
import type { ReplayOutcome } from '#lib/operations-form-state.ts';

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
 * a status region that takes focus, and stays when the delivery is no longer dead-lettered.
 */
export function ReplayForm({ replayable, idempotencyKey, deliveryId, destinationUrl, endpointHref, action }: ReplayFormProps) {
  const form = useRef<HTMLFormElement>(null);
  const status = useRef<HTMLDivElement>(null);
  const [open, setOpen] = useState(false);
  const submit = useCallback(async (_previous: ReplayOutcome, formData: FormData): Promise<ReplayOutcome> => action(formData), [action]);
  const [outcome, formAction, pending] = useActionState(submit, IDLE_REPLAY);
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
          <form ref={form} action={formAction} className={styles['form']} noValidate>
            <input type="hidden" name="idempotencyKey" value={idempotencyKey} />
            <TextField
              id="replay-reason"
              name="reason"
              label="Reason (optional)"
              hint="Stored with the new cycle and in the audit log. Up to 160 characters."
              error={reasonError}
              defaultValue={outcome.kind === 'invalid' ? outcome.reason : undefined}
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
              HookRelay sends the event to <span className={styles['url']}>{destinationUrl}</span> again in a new delivery cycle. Your receiver
              may get it more than once; deduplicate by the webhook-id header.
            </p>
          </ConfirmDialog>
        </section>
      ) : null}
    </>
  );
}
