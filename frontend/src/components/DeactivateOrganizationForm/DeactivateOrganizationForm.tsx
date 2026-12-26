'use client';

import { useActionState, useEffect, useRef } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { DangerZone } from '#components/DangerZone/DangerZone.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import Link from '#components/Link/Link.tsx';
import { TypedConfirmation } from '#components/TypedConfirmation/TypedConfirmation.tsx';
import { IDLE_FORM } from '#lib/form-state.ts';
import { deactivationSentence } from '#lib/offboarding-form-state.ts';
import type { DeactivationState } from '#lib/offboarding-form-state.ts';
import { CONFIRMATION_FIELD } from '#lib/typed-confirmation.ts';
import { brand } from '#lib/brand.ts';

import styles from './DeactivateOrganizationForm.module.css';

export interface DeactivateOrganizationFormProps {
  readonly organizationName: string;
  readonly action: (previous: DeactivationState, formData: FormData) => Promise<DeactivationState>;
}

const FIELD_ID = 'deactivate-organization-confirmation';

/**
 * The organization's danger zone (docs/FRONTEND_PLAN.md F.7 H, design E.5; owners only): the effect
 * of a deactivation and the typed confirmation of the organization's name. After success the panel
 * is replaced by the result (what was revoked, and that queued deliveries still complete), which
 * takes focus because the form is gone; the organization's pages answer 404 from then on, so the
 * page is not refreshed.
 */
export function DeactivateOrganizationForm({ organizationName, action }: DeactivateOrganizationFormProps) {
  const [state, formAction] = useActionState(action, IDLE_FORM as DeactivationState);
  const resultRef = useRef<HTMLDivElement>(null);
  const deactivated = state.deactivated;
  useEffect(() => {
    if (deactivated !== undefined) {
      resultRef.current?.focus();
    }
  }, [deactivated]);
  if (deactivated !== undefined) {
    return (
      <div role="status" tabIndex={-1} ref={resultRef} className={styles['result']}>
        <Banner tone="success">
          <p>{deactivationSentence(deactivated)}</p>
          <p>
            <Link href="/organizations">Go to your organizations</Link>
          </p>
        </Banner>
      </div>
    );
  }
  const error = state.fieldErrors?.[CONFIRMATION_FIELD];
  return (
    <DangerZone id="organization-danger-zone" action="Deactivate this organization">
      <p>
        Every API key of its projects and every open invitation is revoked at once, and no member can open the organization any more.
        Deliveries of events already accepted still complete. Only {brand.productName} support can reactivate it.
      </p>
      <form action={formAction} className={styles['form']} noValidate>
        {state.status === 'error' ? (
          <ErrorSummary result={state} message={state.message} errors={error === undefined ? [] : [[FIELD_ID, error]]} />
        ) : null}
        <TypedConfirmation
          id={FIELD_ID}
          label={
            <>
              Type the organization name, <span className={styles['name']}>{organizationName}</span>, to confirm
            </>
          }
          submitLabel="Deactivate organization"
          pendingLabel="Deactivating…"
          error={error}
          defaultValue={state.values?.[CONFIRMATION_FIELD]}
        />
      </form>
    </DangerZone>
  );
}
