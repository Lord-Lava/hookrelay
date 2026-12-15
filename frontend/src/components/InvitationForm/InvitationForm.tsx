'use client';

import { useActionState, useCallback } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { SelectField, TextField } from '#components/Field/Field.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import type { InvitationFormState } from '#lib/form-state.ts';
import { ROLE_LABELS } from '#lib/roles.ts';
import type { Role } from '#lib/roles.ts';

import styles from './InvitationForm.module.css';

export interface InvitationFormProps {
  /** The Server Action: the form data only, so no earlier result is ever sent back. */
  readonly action: (formData: FormData) => Promise<InvitationFormState>;
  /** The roles the actor may invite to (rank rule): owners all four, admins developer and viewer. */
  readonly roles: readonly Role[];
}

const IDLE: InvitationFormState = { status: 'idle' };

/**
 * "Invite someone" (docs/design/dashboard.md E.7): address and role, validated on the server.
 * The backend emails the accept link to the invited address (docs/EMAIL_PLAN.md E3); the page never
 * sees it and confirms the invitation with a banner.
 */
export function InvitationForm({ action, roles }: InvitationFormProps) {
  // A client function, so React keeps the previous state in the browser and the Server Action
  // receives only the submitted fields.
  const submit = useCallback((_previous: InvitationFormState, formData: FormData) => action(formData), [action]);
  const [state, formAction, pending] = useActionState(submit, IDLE);
  const failed = state.status === 'error';
  const errors = [
    ...(state.fieldErrors?.['email'] === undefined ? [] : [['invitation-email', state.fieldErrors['email']] as const]),
    ...(state.fieldErrors?.['role'] === undefined ? [] : [['invitation-role', state.fieldErrors['role']] as const]),
  ];
  const created = state.status === 'success' ? state.created : undefined;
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
      <div role="status">
        {created === undefined ? null : (
          <Banner tone="success">
            <p>
              Invitation sent to {created.email} ({created.roleLabel}). It expires{' '}
              <RelativeTime dateTime={created.expiresAt} past={false} inline />.
            </p>
          </Banner>
        )}
      </div>
    </div>
  );
}
