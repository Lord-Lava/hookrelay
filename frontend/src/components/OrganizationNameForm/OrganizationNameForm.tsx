'use client';

import { useActionState } from 'react';

import { button } from '#components/Button/Button.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { TextField } from '#components/Field/Field.tsx';
import { IDLE_FORM } from '#lib/form-state.ts';
import type { FormState } from '#lib/form-state.ts';

import styles from './OrganizationNameForm.module.css';

export interface OrganizationNameFormProps {
  readonly action: (previous: FormState, formData: FormData) => Promise<FormState>;
  readonly submitLabel: string;
  readonly pendingLabel: string;
  readonly hint?: string;
  /** The current name (settings); empty for a new organization. */
  readonly defaultName?: string;
}

/**
 * The organization name form of onboarding and settings (design E.3 and E.5). It works without
 * JavaScript (a plain form post to the Server Action); with it, the error summary takes focus and
 * the field shows its error through `aria-describedby` and `aria-invalid`.
 */
export function OrganizationNameForm({ action, submitLabel, pendingLabel, hint, defaultName = '' }: OrganizationNameFormProps) {
  const [state, formAction, pending] = useActionState(action, IDLE_FORM);
  const nameError = state.fieldErrors?.['name'];
  const failed = state.status === 'error';
  return (
    <form action={formAction} className={styles['form']} noValidate>
      {failed ? (
        <ErrorSummary result={state} message={state.message} errors={nameError === undefined ? [] : [['organization-name', nameError]]} />
      ) : null}
      <TextField
        id="organization-name"
        name="name"
        label="Organization name"
        {...(hint === undefined ? {} : { hint })}
        error={nameError}
        defaultValue={failed ? (state.values?.['name'] ?? defaultName) : defaultName}
        required
        maxLength={120}
        autoComplete="organization"
      />
      <button type="submit" className={button.primary} disabled={pending}>
        {pending ? pendingLabel : submitLabel}
      </button>
      <p role="status">{state.status === 'success' ? state.message : ''}</p>
    </form>
  );
}
