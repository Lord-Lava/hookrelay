'use client';

import { Plus, Webhook } from 'lucide-react';
import { useActionState, useCallback, useEffect, useRef, useState } from 'react';
import type { ReactNode } from 'react';

import { button } from '#components/Button/Button.tsx';
import { EmptyState } from '#components/EmptyState/EmptyState.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { TextField } from '#components/Field/Field.tsx';
import Link from '#components/Link/Link.tsx';
import { OneTimeSecret } from '#components/OneTimeSecret/OneTimeSecret.tsx';
import { PageHeader } from '#components/PageHeader/PageHeader.tsx';
import type { Crumb } from '#components/PageHeader/PageHeader.tsx';
import { useAnnounce, useClearPageStatus } from '#components/PageStatus/PageStatus.tsx';
import { IDLE_FORM } from '#lib/form-state.ts';
import type { FormState } from '#lib/form-state.ts';
import type { CreateEndpointFormState } from '#lib/operations-form-state.ts';
import { brand } from '#lib/brand.ts';

import styles from './CreateEndpointForm.module.css';

export interface CreateEndpointFormProps {
  readonly title: string;
  readonly crumbs: readonly Crumb[];
  readonly projectId: string;
  /** The Server Action: the form data only, so no earlier result (and secret) is ever sent back. */
  readonly action: (formData: FormData) => Promise<CreateEndpointFormState>;
  /** The project has no endpoint: the first-use empty state follows the children. */
  readonly empty: boolean;
  /** The endpoint list (server-rendered). */
  readonly children: ReactNode;
  /** Open with the form shown and its URL focused: the overview's "+ Endpoint" (design E.10). */
  readonly initiallyOpen?: boolean;
}

interface CreatedEndpoint {
  readonly id: string;
  readonly url: string;
  readonly signingSecret: string;
}

const FORM_ID = 'create-endpoint';

/**
 * Creating an endpoint (docs/FRONTEND_PLAN.md F.6 D and H.5, design E.13 and E.14) for roles with
 * ENDPOINT_WRITE: "New endpoint" reveals the form, the URL is a text field with an `https://` hint
 * (the backend validates it), and the new signing secret is shown once in a {@link OneTimeSecret}.
 * The secret lives only in this component's state, outside every live region: a visually hidden
 * status line says that the endpoint was created, and the panel moves focus to its warning. Done
 * and leaving the page discard it; a reload or a later visit never shows it again. After Done the
 * page's status region says so until the next action.
 */
export function CreateEndpointForm({ title, crumbs, projectId, action, empty, children, initiallyOpen = false }: CreateEndpointFormProps) {
  const [open, setOpen] = useState(initiallyOpen);
  const [created, setCreated] = useState<CreatedEndpoint | null>(null);
  const announce = useAnnounce();
  const clearPageStatus = useClearPageStatus();
  const toggle = useRef<HTMLButtonElement>(null);
  const fields = useRef<HTMLDivElement>(null);

  const submit = useCallback(
    async (_previous: FormState, formData: FormData): Promise<FormState> => {
      clearPageStatus();
      const { created: endpoint, ...result } = await action(formData);
      if (endpoint !== undefined) {
        setCreated({ id: endpoint.id, url: endpoint.url, signingSecret: endpoint.signingSecret });
      }
      return result;
    },
    [action, clearPageStatus],
  );
  const [state, formAction, pending] = useActionState(submit, IDLE_FORM);
  const createdUrl = created?.url ?? null;
  const done = useCallback(() => {
    if (createdUrl !== null) {
      announce(`Endpoint ${createdUrl} created. The signing secret is no longer shown.`);
    }
    setCreated(null);
  }, [createdUrl, announce]);

  useEffect(() => {
    if (open) {
      fields.current?.querySelector('input')?.focus();
    }
  }, [open]);

  const failed = state.status === 'error';
  const urlError = state.fieldErrors?.['url'];
  const descriptionError = state.fieldErrors?.['description'];
  const errors: [string, string][] = [];
  if (urlError !== undefined) {
    errors.push(['endpoint-url', urlError]);
  }
  if (descriptionError !== undefined) {
    errors.push(['endpoint-description', descriptionError]);
  }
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
            New endpoint
          </button>
        }
      />
      <section id={FORM_ID} aria-labelledby={`${FORM_ID}-heading`} className={styles['section']} hidden={!open}>
        <h2 id={`${FORM_ID}-heading`}>New endpoint</h2>
        <form action={formAction} className={styles['form']} noValidate>
          {failed ? <ErrorSummary result={state} message={state.message} errors={errors} /> : null}
          <div className={styles['fields']} ref={fields}>
            <TextField
              id="endpoint-url"
              name="url"
              label="Endpoint URL"
              hint="HTTPS only, port 443. Redirects are never followed."
              error={urlError}
              defaultValue={failed ? state.values?.['url'] : undefined}
              required
              autoComplete="off"
            />
            <TextField
              id="endpoint-description"
              name="description"
              label="Description (optional)"
              hint="Up to 160 characters, shown only in this dashboard."
              error={descriptionError}
              defaultValue={failed ? state.values?.['description'] : undefined}
              autoComplete="off"
            />
          </div>
          <div className={styles['actions']}>
            <button type="submit" className={button.primary} disabled={pending}>
              {pending ? 'Creating…' : 'Create endpoint'}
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
        </form>
      </section>
      {/* Only a short line is announced: the secret stays out of every live region. */}
      <div role="status">{created === null ? null : <p className="visuallyHidden">Endpoint {created.url} created.</p>}</div>
      {created === null ? null : (
        <div className={styles['result']}>
          <OneTimeSecret
            warning="Store this signing secret now; it cannot be shown again."
            label={`Signing secret of ${created.url}`}
            value={created.signingSecret}
            onDone={done}
          >
            <p>Your receiver uses it to verify the webhook-signature header.</p>
            <p>
              The endpoint receives nothing until it subscribes to event types.{' '}
              <Link href={`/projects/${projectId}/endpoints/${created.id}#subscriptions`}>Add subscriptions</Link>
            </p>
          </OneTimeSecret>
        </div>
      )}
      {children}
      {empty ? (
        <EmptyState
          icon={Webhook}
          title="No endpoints yet"
          text={`An endpoint is the HTTPS URL ${brand.productName} delivers your events to.`}
          action={
            <button type="button" className={button.primary} onClick={openForm}>
              <Plus className={button.icon} />
              Add an endpoint
            </button>
          }
        />
      ) : null}
    </>
  );
}
