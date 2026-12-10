'use client';

import { useActionState, useEffect, useRef } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { DangerZone } from '#components/DangerZone/DangerZone.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import Link from '#components/Link/Link.tsx';
import { TypedConfirmation } from '#components/TypedConfirmation/TypedConfirmation.tsx';
import { IDLE_FORM } from '#lib/form-state.ts';
import type { AccountDeletionState } from '#lib/offboarding-form-state.ts';
import { ACCOUNT_DELETION_PHRASE, CONFIRMATION_FIELD } from '#lib/typed-confirmation.ts';

import styles from './DeleteAccountForm.module.css';

export interface DeleteAccountFormProps {
  readonly action: (previous: AccountDeletionState, formData: FormData) => Promise<AccountDeletionState>;
}

const FIELD_ID = 'delete-account-confirmation';

/**
 * Account deletion (docs/FRONTEND_PLAN.md F.7 H, design E.20): the danger zone with the typed
 * confirmation "delete my account". A deletion the backend accepted redirects (the Server Action
 * ends the session); a 409 lists the organizations the user is the only owner of, each linked to
 * its members page, in a banner that takes focus, and the session stays.
 */
export function DeleteAccountForm({ action }: DeleteAccountFormProps) {
  const [state, formAction] = useActionState(action, IDLE_FORM as AccountDeletionState);
  const blockersRef = useRef<HTMLDivElement>(null);
  const soleOwnerOf = state.soleOwnerOf;
  useEffect(() => {
    if (soleOwnerOf !== undefined) {
      blockersRef.current?.focus();
    }
  }, [state, soleOwnerOf]);
  const error = state.fieldErrors?.[CONFIRMATION_FIELD];
  return (
    <DangerZone id="account-danger-zone" action="Delete your account">
      <p>
        Your memberships end at once and you are signed out everywhere. This cannot be undone. Organizations you are the only owner of
        must get another owner, or be deactivated, first.
      </p>
      {soleOwnerOf === undefined ? null : (
        <Banner tone="danger" title="You are the only owner of these organizations" focusable ref={blockersRef}>
          <p>Make another member an owner of each, or deactivate it, then try again.</p>
          <ul className={styles['organizations']}>
            {soleOwnerOf.map((organization) => (
              <li key={organization.id}>
                {organization.name === null ? (
                  'An organization you own'
                ) : (
                  <Link href={`/organizations/${organization.id}/members`}>{organization.name}</Link>
                )}
              </li>
            ))}
          </ul>
        </Banner>
      )}
      <form action={formAction} className={styles['form']} noValidate>
        {state.status === 'error' && soleOwnerOf === undefined ? (
          <ErrorSummary result={state} message={state.message} errors={error === undefined ? [] : [[FIELD_ID, error]]} />
        ) : null}
        <TypedConfirmation
          id={FIELD_ID}
          label={`Type ${ACCOUNT_DELETION_PHRASE} to confirm`}
          submitLabel="Delete my account"
          pendingLabel="Deleting…"
          error={error}
          defaultValue={state.values?.[CONFIRMATION_FIELD]}
        />
      </form>
    </DangerZone>
  );
}
