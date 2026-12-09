'use client';

import { useActionState, useCallback } from 'react';

import { button } from '#components/Button/Button.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { TextField } from '#components/Field/Field.tsx';
import { useAnnounce } from '#components/PageStatus/PageStatus.tsx';
import { IDLE_FORM } from '#lib/form-state.ts';
import type { FormState } from '#lib/form-state.ts';

import styles from './EndpointDetailsForm.module.css';

export interface EndpointDetailsFormProps {
  readonly url: string;
  readonly description: string | null;
  /** The Server Action: the form data only. */
  readonly action: (formData: FormData) => Promise<FormState>;
}

/**
 * The details of an endpoint (docs/design/dashboard.md E.15) for roles with ENDPOINT_WRITE: the URL
 * and the description. A new URL moves the endpoint's queued deliveries to it; an empty description
 * removes it. The backend validates the URL; its refusal is shown on the field, and "Endpoint saved."
 * in the page's status region.
 */
export function EndpointDetailsForm({ url, description, action }: EndpointDetailsFormProps) {
  const announce = useAnnounce();
  const submit = useCallback(
    async (_previous: FormState, formData: FormData): Promise<FormState> => {
      const result = await action(formData);
      if (result.status === 'success') {
        announce(result.message ?? 'Endpoint saved.');
      }
      return result;
    },
    [action, announce],
  );
  const [state, formAction, pending] = useActionState(submit, IDLE_FORM);
  const failed = state.status === 'error';
  const urlError = state.fieldErrors?.['url'];
  const descriptionError = state.fieldErrors?.['description'];
  const errors: [string, string][] = [];
  if (urlError !== undefined) {
    errors.push(['endpoint-details-url', urlError]);
  }
  if (descriptionError !== undefined) {
    errors.push(['endpoint-details-description', descriptionError]);
  }
  return (
    <form action={formAction} className={styles['form']} noValidate>
      {failed ? <ErrorSummary result={state} message={state.message} errors={errors} /> : null}
      <TextField
        id="endpoint-details-url"
        name="url"
        label="Endpoint URL"
        hint="HTTPS only, port 443. Queued deliveries move to a new URL."
        error={urlError}
        defaultValue={failed ? state.values?.['url'] : url}
        required
        autoComplete="off"
      />
      <TextField
        id="endpoint-details-description"
        name="description"
        label="Description (optional)"
        hint="Up to 160 characters, shown only in this dashboard."
        error={descriptionError}
        defaultValue={failed ? state.values?.['description'] : (description ?? '')}
        autoComplete="off"
      />
      <div>
        <button type="submit" className={button.primary} disabled={pending}>
          {pending ? 'Saving…' : 'Save changes'}
        </button>
      </div>
    </form>
  );
}
