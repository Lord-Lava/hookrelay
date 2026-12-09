'use client';

import { useActionState } from 'react';

import { button } from '#components/Button/Button.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { SelectField, TextField } from '#components/Field/Field.tsx';
import Link from '#components/Link/Link.tsx';
import { ENVIRONMENT_LABELS, ENVIRONMENTS } from '#lib/environments.ts';
import { IDLE_FORM } from '#lib/form-state.ts';
import type { FormState } from '#lib/form-state.ts';

import styles from './ProjectForm.module.css';

export interface ProjectFormProps {
  /** `create` (name and environment, design E.9) or `rename` (the name only, design E.11). */
  readonly mode: 'create' | 'rename';
  readonly action: (previous: FormState, formData: FormData) => Promise<FormState>;
  /** The current name (rename); empty for a new project. */
  readonly defaultName?: string;
  /** Where "Cancel" of the creation form goes (the organization overview). */
  readonly cancelHref?: string;
}

/** The environment `<select>` starts on this empty choice: the owner picks deliberately (plan F.5 H). */
const ENVIRONMENT_OPTIONS = [
  { value: '', label: 'Choose an environment' },
  ...ENVIRONMENTS.map((environment) => ({ value: environment, label: ENVIRONMENT_LABELS[environment] })),
];

/**
 * The project form (docs/FRONTEND_PLAN.md F.5 H): the name, validated on the server with zod, and
 * at creation the environment, which has no default and cannot be changed later. It works without
 * JavaScript (a plain form post to the Server Action); with it, the error summary takes focus and
 * each field shows its error through `aria-describedby` and `aria-invalid`. There is no
 * `maxLength`: the backend counts code points, which `maxLength` does not, and a longer name gets
 * a field error instead of being cut silently.
 */
export function ProjectForm({ mode, action, defaultName = '', cancelHref }: ProjectFormProps) {
  const [state, formAction, pending] = useActionState(action, IDLE_FORM);
  const failed = state.status === 'error';
  const nameError = state.fieldErrors?.['name'];
  const environmentError = state.fieldErrors?.['environment'];
  const errors = [
    ...(nameError === undefined ? [] : [['project-name', nameError] as const]),
    ...(environmentError === undefined ? [] : [['project-environment', environmentError] as const]),
  ];
  return (
    <form action={formAction} className={styles['form']} noValidate>
      {failed ? <ErrorSummary result={state} message={state.message} errors={errors} /> : null}
      <TextField
        id="project-name"
        name="name"
        label="Project name"
        {...(mode === 'create' ? { hint: 'Unique within the organization for each environment. 1 to 120 characters.' } : {})}
        error={nameError}
        defaultValue={failed ? (state.values?.['name'] ?? defaultName) : defaultName}
        required
        autoComplete="off"
      />
      {mode === 'create' ? (
        <SelectField
          id="project-environment"
          name="environment"
          label="Environment"
          hint="It cannot be changed later."
          error={environmentError}
          options={ENVIRONMENT_OPTIONS}
          defaultValue={failed ? (state.values?.['environment'] ?? '') : ''}
          required
        />
      ) : null}
      <div className={styles['actions']}>
        <button type="submit" className={button.primary} disabled={pending}>
          {mode === 'create' ? (pending ? 'Creating…' : 'Create project') : pending ? 'Saving…' : 'Save name'}
        </button>
        {cancelHref === undefined ? null : <Link href={cancelHref}>Cancel</Link>}
      </div>
      {mode === 'rename' ? <p role="status">{state.status === 'success' ? state.message : ''}</p> : null}
    </form>
  );
}
