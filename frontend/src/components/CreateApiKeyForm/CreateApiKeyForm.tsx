'use client';

import { KeyRound, Plus } from 'lucide-react';
import { useActionState, useCallback, useEffect, useRef, useState } from 'react';
import type { ReactNode } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button } from '#components/Button/Button.tsx';
import { EmptyState } from '#components/EmptyState/EmptyState.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { TextField } from '#components/Field/Field.tsx';
import { OneTimeSecret } from '#components/OneTimeSecret/OneTimeSecret.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import type { Crumb } from '#components/PageHeader/PageHeader.tsx';
import type { ApiKeyFormState } from '#lib/api-key-form-state.ts';
import { IDLE_FORM } from '#lib/form-state.ts';
import type { FormState } from '#lib/form-state.ts';

import styles from './CreateApiKeyForm.module.css';

export interface CreateApiKeyFormProps {
  readonly title: string;
  readonly crumbs: readonly Crumb[];
  /** The Server Action: the form data only, so no earlier result (and secret) is ever sent back. */
  readonly action: (formData: FormData) => Promise<ApiKeyFormState>;
  /** The project has no key to list: the first-use empty state follows the children. */
  readonly empty: boolean;
  /** The key list, or only its revoked-keys link when it is empty (server-rendered). */
  readonly children: ReactNode;
}

interface CreatedKey {
  readonly name: string;
  readonly secret: string;
}

const FORM_ID = 'create-api-key';

/**
 * Creating an API key (docs/FRONTEND_PLAN.md F.5 H, design E.12) for roles with API_KEY_MANAGE:
 * the page header's "Create key" reveals the form; the key name is validated on the server with
 * zod; the new key's secret is shown once in a {@link OneTimeSecret} with "Store this key now; it
 * cannot be shown again". The secret exists only in this component's state: Done and `pagehide`
 * discard it, and a reload or a later visit never shows it again.
 */
export function CreateApiKeyForm({ title, crumbs, action, empty, children }: CreateApiKeyFormProps) {
  const [open, setOpen] = useState(false);
  const [created, setCreated] = useState<CreatedKey | null>(null);
  const [dismissedName, setDismissedName] = useState<string | null>(null);
  const toggle = useRef<HTMLButtonElement>(null);
  const fields = useRef<HTMLDivElement>(null);

  const submit = useCallback(
    async (_previous: FormState, formData: FormData): Promise<FormState> => {
      const { created: key, ...result } = await action(formData);
      if (key !== undefined) {
        setCreated({ name: key.name, secret: key.secret });
        setDismissedName(null);
      }
      return result;
    },
    [action],
  );
  const [state, formAction, pending] = useActionState(submit, IDLE_FORM);
  const createdName = created?.name ?? null;
  const done = useCallback(() => {
    if (createdName !== null) {
      setDismissedName(createdName);
    }
    setCreated(null);
  }, [createdName]);

  useEffect(() => {
    if (open) {
      fields.current?.querySelector('input')?.focus();
    }
  }, [open]);

  const failed = state.status === 'error';
  const nameError = state.fieldErrors?.['name'];
  const openForm = (): void => setOpen(true);
  return (
    <>
      <PageHeader
        title={title}
        crumbs={crumbs}
        action={
          <button
            type="button"
            ref={toggle}
            className={button.primary}
            aria-expanded={open}
            aria-controls={FORM_ID}
            onClick={() => setOpen((current) => !current)}
          >
            <Plus className={button.icon} />
            Create key
          </button>
        }
      />
      <section id={FORM_ID} aria-labelledby={`${FORM_ID}-heading`} className={styles['section']} hidden={!open}>
        <h2 id={`${FORM_ID}-heading`}>Create an API key</h2>
        <form action={formAction} className={styles['form']} noValidate>
          {failed ? <ErrorSummary result={state} message={state.message} errors={nameError === undefined ? [] : [['api-key-name', nameError]]} /> : null}
          <div className={styles['fields']} ref={fields}>
            <TextField
              id="api-key-name"
              name="name"
              label="Key name"
              hint='Where the key is used, for example "orders service". 1 to 80 characters.'
              error={nameError}
              defaultValue={failed ? state.values?.['name'] : undefined}
              required
              autoComplete="off"
            />
            <div className={styles['actions']}>
              <button type="submit" className={button.primary} disabled={pending}>
                {pending ? 'Creating…' : 'Create key'}
              </button>
              <button
                type="button"
                className={button.secondary}
                disabled={pending}
                onClick={() => {
                  setOpen(false);
                  toggle.current?.focus();
                }}
              >
                Cancel
              </button>
            </div>
          </div>
        </form>
      </section>
      {/* Only a short line is announced: the key itself stays out of every live region, so a screen
          reader never reads the secret aloud on its own. */}
      <div role="status">
        {created === null ? null : <p className="visuallyHidden">API key &quot;{created.name}&quot; created.</p>}
        {created === null && dismissedName !== null ? (
          <div className={styles['result']}>
            <Banner tone="success">
              <p>API key &ldquo;{dismissedName}&rdquo; created. The key is no longer shown.</p>
            </Banner>
          </div>
        ) : null}
      </div>
      {created === null ? null : (
        <div className={styles['result']}>
          <OneTimeSecret warning="Store this key now; it cannot be shown again." label={`API key "${created.name}"`} value={created.secret} onDone={done}>
            <p>Your services send it with each request to the machine API.</p>
          </OneTimeSecret>
        </div>
      )}
      {children}
      {empty ? (
        <EmptyState
          icon={KeyRound}
          title="No API keys yet"
          text="A key lets your services send events to this project."
          action={
            <button type="button" className={button.primary} onClick={openForm}>
              <Plus className={button.icon} />
              Create a key
            </button>
          }
        />
      ) : null}
    </>
  );
}
