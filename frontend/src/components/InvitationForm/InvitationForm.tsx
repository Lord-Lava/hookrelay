'use client';

import { useActionState, useCallback, useState } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { SelectField, TextField } from '#components/Field/Field.tsx';
import { OneTimeSecret } from '#components/OneTimeSecret/OneTimeSecret.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import type { InvitationFormState } from '#lib/form-state.ts';
import { ROLE_LABELS } from '#lib/roles.ts';
import type { Role } from '#lib/roles.ts';

import styles from './InvitationForm.module.css';

export interface InvitationFormProps {
  /** The Server Action: the form data only, so no earlier result (and its accept link) is ever sent back. */
  readonly action: (formData: FormData) => Promise<InvitationFormState>;
  /** The roles the actor may invite to (rank rule): owners all four, admins developer and viewer. */
  readonly roles: readonly Role[];
}

const IDLE: InvitationFormState = { status: 'idle' };

/**
 * "Invite someone" (docs/design/dashboard.md E.7): address and role, validated on the server. The
 * accept link of a new invitation is shown once in a {@link OneTimeSecret}: it exists only in this
 * component's state, and Done or leaving the page discards it.
 */
export function InvitationForm({ action, roles }: InvitationFormProps) {
  // A client function, so React keeps the previous state (with the one-time link) in the browser and
  // the Server Action receives only the submitted fields.
  const submit = useCallback((_previous: InvitationFormState, formData: FormData) => action(formData), [action]);
  const [state, formAction, pending] = useActionState(submit, IDLE);
  const [dismissed, setDismissed] = useState<InvitationFormState | null>(null);
  const dismiss = useCallback(() => setDismissed(state), [state]);
  const failed = state.status === 'error';
  const errors = [
    ...(state.fieldErrors?.['email'] === undefined ? [] : [['invitation-email', state.fieldErrors['email']] as const]),
    ...(state.fieldErrors?.['role'] === undefined ? [] : [['invitation-role', state.fieldErrors['role']] as const]),
  ];
  const created = state.created !== undefined && dismissed !== state ? state.created : undefined;
  return (
    <div className={styles['form']}>
      <form action={formAction} className={styles['form']} noValidate>
        {failed ? <ErrorSummary result={state} message={state.message} errors={errors} /> : null}
        <div className={styles['fields']}>
          <TextField
            id="invitation-email"
            name="email"
            type="email"
            label="Email address"
            error={state.fieldErrors?.['email']}
            defaultValue={failed ? state.values?.['email'] : undefined}
            required
            maxLength={320}
            autoComplete="off"
          />
          <SelectField
            id="invitation-role"
            name="role"
            label="Role"
            error={state.fieldErrors?.['role']}
            options={roles.map((role) => ({ value: role, label: ROLE_LABELS[role] }))}
            defaultValue={failed ? state.values?.['role'] : roles.includes('developer') ? 'developer' : roles[0]}
            required
          />
          <button type="submit" className={button.primary} disabled={pending}>
            {pending ? 'Creating…' : 'Create invitation'}
          </button>
        </div>
        <p className={styles['note']}>Inviting an address again replaces its open invitation.</p>
      </form>
      {/* Only a short line is announced: the link itself stays out of every live region, so a
          screen reader never reads the secret aloud on its own. */}
      <div role="status">
        {created === undefined ? null : <p className="visuallyHidden">Invitation created. Copy the link below.</p>}
        {state.status === 'success' && created === undefined && dismissed === state ? (
          <Banner tone="success">
            <p>Invitation created. The link is no longer shown.</p>
          </Banner>
        ) : null}
      </div>
      {created === undefined ? null : (
        <OneTimeSecret warning="Copy this link now; it cannot be shown again." label="Invitation link" value={created.acceptUrl} onDone={dismiss}>
          <p>
            Invitation link for {created.email} ({created.roleLabel}), valid until{' '}
            <RelativeTime dateTime={created.expiresAt} variant="detail" />. HookRelay does not email it; send it yourself. It works
            once, for that address only.
          </p>
        </OneTimeSecret>
      )}
    </div>
  );
}
