'use client';

import { useActionState, useCallback, useState, useTransition } from 'react';
import type { ReactNode } from 'react';

import { Banner } from '#components/Banner/Banner.tsx';
import { button, classes } from '#components/Button/Button.tsx';
import { DataTable } from '#components/DataTable/DataTable.tsx';
import { ErrorSummary } from '#components/ErrorSummary/ErrorSummary.tsx';
import { TextField } from '#components/Field/Field.tsx';
import { useAnnounce, useClearPageStatus } from '#components/PageStatus/PageStatus.tsx';
import { RelativeTime } from '#components/RelativeTime/RelativeTime.tsx';
import { TruncatedText } from '#components/TruncatedText/TruncatedText.tsx';
import { IDLE_FORM } from '#lib/form-state.ts';
import type { FormState } from '#lib/form-state.ts';

import styles from './SubscriptionList.module.css';

export interface SubscriptionRow {
  readonly id: string;
  readonly eventType: string;
  readonly createdAt: string;
}

export interface SubscriptionListProps {
  readonly rows: readonly SubscriptionRow[];
  /** Whether the role may change subscriptions (ENDPOINT_WRITE; display only, the backend decides). */
  readonly canWrite: boolean;
  readonly subscribe: (formData: FormData) => Promise<FormState>;
  readonly unsubscribe: (formData: FormData) => Promise<FormState>;
  /** The offset pager (server-rendered). */
  readonly children?: ReactNode;
}

function UnsubscribeButton({ eventType, unsubscribe, onFailed }: { readonly eventType: string; readonly unsubscribe: SubscriptionListProps['unsubscribe']; readonly onFailed: (message: string) => void }) {
  const [pending, startTransition] = useTransition();
  const announce = useAnnounce();
  const clearPageStatus = useClearPageStatus();
  return (
    <button
      type="button"
      className={classes(button.ghostDanger, button.compact)}
      disabled={pending}
      onClick={() => {
        clearPageStatus();
        startTransition(async () => {
          const data = new FormData();
          data.set('eventType', eventType);
          const result = await unsubscribe(data);
          if (result.status === 'error') {
            onFailed(result.message ?? 'The subscription was not removed.');
            return;
          }
          announce(result.message ?? `Unsubscribed from ${eventType}.`);
        });
      }}
    >
      {pending ? 'Unsubscribing…' : 'Unsubscribe'}
      <span className="visuallyHidden"> {eventType}</span>
    </button>
  );
}

/**
 * An endpoint's subscriptions (docs/FRONTEND_PLAN.md F.6 D, design E.15): the subscribe form (an
 * event type of the console's pattern, validated on the server) and the active subscriptions with
 * "Unsubscribe", which needs no dialog because it is reversible. Results appear in the page's
 * status region; a failure next to the list. Viewers see the list only.
 */
export function SubscriptionList({ rows, canWrite, subscribe, unsubscribe, children }: SubscriptionListProps) {
  const announce = useAnnounce();
  const clearPageStatus = useClearPageStatus();
  const [failure, setFailure] = useState<string | null>(null);
  const submit = useCallback(
    async (_previous: FormState, formData: FormData): Promise<FormState> => {
      clearPageStatus();
      setFailure(null);
      const result = await subscribe(formData);
      if (result.status === 'success') {
        announce(result.message ?? 'Subscribed.');
      }
      return result;
    },
    [subscribe, announce, clearPageStatus],
  );
  const [state, formAction, pending] = useActionState(submit, IDLE_FORM);
  const failed = state.status === 'error';
  const eventTypeError = state.fieldErrors?.['eventType'];
  return (
    <>
      {canWrite ? (
        <form action={formAction} className={styles['form']} noValidate>
          {failed ? <ErrorSummary result={state} message={state.message} errors={eventTypeError === undefined ? [] : [['subscription-event-type', eventTypeError]]} /> : null}
          <div className={styles['fields']}>
            <TextField
              id="subscription-event-type"
              name="eventType"
              label="Event type"
              hint="Lower case, dot separated, for example order.created."
              error={eventTypeError}
              defaultValue={failed ? state.values?.['eventType'] : undefined}
              required
              autoComplete="off"
            />
            <button type="submit" className={button.primary} disabled={pending}>
              {pending ? 'Subscribing…' : 'Subscribe'}
            </button>
          </div>
        </form>
      ) : null}
      {failure === null ? null : (
        <Banner tone="danger" role="alert">
          <p>{failure}</p>
        </Banner>
      )}
      {rows.length === 0 ? (
        <p className={styles['empty']}>No subscriptions yet. The endpoint receives nothing until it subscribes to an event type.</p>
      ) : (
        <DataTable
          id="subscriptions-caption"
          caption="Subscriptions"
          captionHidden
          columns={canWrite ? ['Event type', 'Subscribed since', 'Actions'] : ['Event type', 'Subscribed since']}
          hiddenColumns={['Actions']}
          className={styles['table']}
        >
          {rows.map((row) => (
            <tr key={row.id}>
              <th scope="row" className={styles['eventType']}>
                <TruncatedText text={row.eventType} />
              </th>
              <td>
                <RelativeTime dateTime={row.createdAt} />
              </td>
              {canWrite ? (
                <td>
                  <UnsubscribeButton eventType={row.eventType} unsubscribe={unsubscribe} onFailed={setFailure} />
                </td>
              ) : null}
            </tr>
          ))}
        </DataTable>
      )}
      {children}
    </>
  );
}
